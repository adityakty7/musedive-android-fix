package gg.neighbor.musedive.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import java.io.File
import kotlin.concurrent.thread

/** Local Hey Nova phrase matching. Stored features stay in noBackupFilesDir. */
class WakeWordService : Service() {
    @Volatile private var running = false
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        WakeDiag.stage(this, "service onStartCommand action=${intent?.action}")
        // startForeground first, always: a foreground service that stops
        // without calling it crashes the whole app (and the bridge with it).
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Wake phrase", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 0, Intent(this, WakeWordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        val notification: Notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Listening for Hey Nova")
            .setContentText("Wake detection runs on your phone.")
            .addAction(Notification.Action.Builder(null, "Stop listening", stop).build())
            .setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else startForeground(NOTIF_ID, notification)
        // This :wake process never touches the "bridge" preferences: its cached copy goes stale,
        // and writing it back could undo the owner's Stop. Callers start the service only while
        // enabled and not stopped, and Stop uses stopService.
        if (intent?.action == ACTION_STOP) {
            sendBroadcast(Intent(this, BridgeReceiver::class.java).setAction(BridgeReceiver.WAKE_OFF))
            running = false
            stopSelf(); return START_NOT_STICKY
        }
        WakeDiag.stage(this, "permission check")
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            WakeDiag.stage(this, "FAILED: microphone permission not granted")
            fail("microphone permission not granted")
            return START_NOT_STICKY
        }
        if (!running) {
            WakeDiag.stage(this, "starting worker thread")
            running = true; worker = thread(name = "wake-nova") { listenLoop() }
        } else WakeDiag.stage(this, "already running")
        // Not sticky: a restart from the background gets no microphone on
        // Android 11+ and would show "listening" while hearing silence.
        return START_NOT_STICKY
    }

    /** Threshold from a plain file (prefs are per-process cached; Bridge writes the file). */
    private fun readThreshold(): Float =
        runCatching { File(filesDir, "wake-threshold.txt").readText().trim().toFloat() }
            .getOrDefault(DEFAULT_THRESHOLD).coerceIn(0.36f, 0.75f)

    private fun listenLoop() {
        var record: AudioRecord? = null
        try {
            val matcher = Nova.Matcher(Nova.load(File(noBackupFilesDir, "nova.dat")))
            var threshold = readThreshold()
            WakeDiag.stage(this, "Nova templates loaded, threshold=$threshold")

            val minBuf = AudioRecord.getMinBufferSize(
                16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, 16000))
            WakeDiag.stage(this, "AudioRecord state=${record.state} minBuf=$minBuf")
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                WakeDiag.stage(this, "FAILED: AudioRecord not initialized")
                fail("microphone unavailable (permission?)"); return
            }
            val audio = getSystemService(AudioManager::class.java)
            val chunk = ShortArray(CHUNK) // 80 ms
            var listening = false
            var yielding = false
            var cooldownUntil = 0L
            var resumeFailures = 0
            var lastPausedHeartbeat = 0L
            var pauseReason = ""
            var museForeground = false
            var lastForegroundCheck = 0L
            var lastThresholdCheck = 0L
            var firstReadDone = false
            var firstScoreDone = false
            var lastHeartbeat = 0L
            var iteration = 0L
            var scoreCount = 0L
            var maxScore = 0f
            var restarts = 0

            fun resetBuffers() {
                maxScore = 0f; matcher.reset()
            }

            while (running) {
                val now = SystemClock.elapsedRealtime()
                // Yield is a fixed cooldown only. Waiting for recording
                // configurations to empty deadlocked test24 into single-use:
                // Muse's voice session can keep a recording configuration
                // alive long after the interaction, so yielding never
                // cleared and listening never resumed. Muse-foreground,
                // other-app-recording and call are independent pause
                // reasons below and cover the real mic conflicts.
                if (yielding && now >= cooldownUntil) {
                    yielding = false
                    WakeDiag.stage(this, "cooldown over; resuming when pause reasons clear")
                }
                if (now - lastForegroundCheck >= 250) {
                    lastForegroundCheck = now
                    museForeground = WakeForeground.museInForeground(this)
                }
                if (now - lastThresholdCheck >= 1000) {
                    lastThresholdCheck = now
                    val t = readThreshold()
                    if (t != threshold) { threshold = t; WakeDiag.stage(this, "threshold=$threshold") }
                }
                val otherRecording = Build.VERSION.SDK_INT >= 28 &&
                    audio.activeRecordingConfigurations.any {
                        it.clientAudioSessionId != record!!.audioSessionId
                    }
                val reasons = buildList {
                    if (yielding) add("cooldown-after-trigger")
                    if (audio.mode != AudioManager.MODE_NORMAL) add("call")
                    // Talking to Muse itself: saying the name while dictating
                    // must not reopen Muse and kill the recording (test22).
                    if (museForeground) add("muse-foreground")
                    if (otherRecording) add("other-app-recording")
                }
                // Release the microphone while paused, not just ignore it.
                if (reasons.isNotEmpty()) {
                    val reason = reasons.joinToString("+")
                    if (listening) {
                        record!!.stop(); listening = false
                        resetBuffers() // audio heard before the pause must not trigger after it
                    }
                    if (reason != pauseReason) {
                        pauseReason = reason
                        WakeDiag.stage(this, "paused: $reason")
                    }
                    if (now - lastPausedHeartbeat >= 10_000) {
                        lastPausedHeartbeat = now
                        WakeDiag.stage(this, "paused heartbeat: $reason " +
                            "foreground=${WakeForeground.read(this)} " +
                            "recordingConfigs=${audio.activeRecordingConfigurations.size} " +
                            "mode=${audio.mode}")
                    }
                    Thread.sleep(250); continue
                }
                if (pauseReason.isNotEmpty()) {
                    WakeDiag.stage(this, "resumed (was: $pauseReason)")
                    pauseReason = ""
                }
                if (!listening) {
                    // After a pause released the mic to Muse, startRecording
                    // on the stopped AudioRecord can silently fail to reach
                    // RECORDING (test24 single-use: this retried forever
                    // with no log and no mic). Recreate the AudioRecord
                    // after a few failures instead of spinning on a dead one.
                    val started = runCatching {
                        record!!.startRecording()
                        record!!.recordingState == AudioRecord.RECORDSTATE_RECORDING
                    }.getOrDefault(false)
                    if (!started) {
                        resumeFailures++
                        WakeDiag.stage(this, "resume failed attempt=$resumeFailures " +
                            "state=${runCatching { record!!.state }.getOrNull()} " +
                            "recordingState=${runCatching { record!!.recordingState }.getOrNull()}")
                        if (resumeFailures >= 3) {
                            runCatching { record!!.stop() }
                            runCatching { record!!.release() }
                            record = AudioRecord(
                                MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                                maxOf(minBuf, 16000))
                            resumeFailures = 0
                            WakeDiag.stage(this, "AudioRecord recreated state=${record!!.state}")
                            if (record!!.state != AudioRecord.STATE_INITIALIZED) {
                                fail("microphone unavailable on resume"); return
                            }
                        }
                        Thread.sleep(1000); continue
                    }
                    resumeFailures = 0
                    listening = true
                    WakeDiag.stage(this, "recording started; entering score loop")
                }
                iteration++
                try {
                    // Fill one exact 80 ms chunk.
                    var filled = 0
                    while (filled < CHUNK && running) {
                        val n = record!!.read(chunk, filled, CHUNK - filled)
                        if (n < 0) throw IllegalStateException("microphone read error $n")
                        if (n == 0) { Thread.sleep(20); continue }
                        filled += n
                    }
                    if (!firstReadDone) { firstReadDone = true; WakeDiag.stage(this, "first read n=$CHUNK") }
                    if (!running) break
                    val score = matcher.feed(chunk)
                    if (score != null) {
                        restarts = 0
                        scoreCount++
                        if (score > maxScore) maxScore = score
                        if (!firstScoreDone) {
                            firstScoreDone = true
                            WakeDiag.stage(this, "first score=$score threshold=$threshold")
                        }
                        WakeDiag.stage(this, "Nova phrase score=$score threshold=$threshold")
                        if (score >= threshold && running) {
                            WakeDiag.stage(this, "KEYWORD detected: hey_nova score=$score threshold=$threshold")
                            resetBuffers()
                            yielding = true
                            cooldownUntil = SystemClock.elapsedRealtime() + COOLDOWN_MS
                            WakeDiag.stage(this, "cooldown ${COOLDOWN_MS}ms after trigger")
                            // Hand off the microphone before launching the assistant.
                            record!!.stop()
                            listening = false
                            onWake()
                            continue
                        }
                    }
                    val nowMs = SystemClock.elapsedRealtime()
                    if (nowMs - lastHeartbeat >= 3000) {
                        lastHeartbeat = nowMs
                        WakeDiag.stage(this, "heartbeat: iter=$iteration scores=$scoreCount " +
                            "maxScore=${"%.3f".format(maxScore)} threshold=$threshold " +
                            "recordingState=${record!!.recordingState}")
                        maxScore = 0f
                    }
                } catch (e: Throwable) {
                    // Recover in place: stop + recreate AudioRecord on resume.
                    // Never die single-use from a transient mic/model error;
                    // only repeated failures within a short window are fatal.
                    WakeDiag.stage(this, "FAILED iter $iteration: ${e.javaClass.name}: ${e.message} (restarts=$restarts)")
                    if (restarts >= 5) { fail("wake loop failed: ${e.javaClass.simpleName}: ${e.message}"); break }
                    restarts++
                    runCatching { record!!.stop() }
                    listening = false
                    resumeFailures = 3 // force recreation on next resume
                    resetBuffers()
                    WakeDiag.stage(this, "recovering: buffers reset, AudioRecord will be recreated")
                    Thread.sleep(1000)
                }
            }
        } catch (e: Throwable) {
            WakeDiag.stage(this, "FAILED loop: ${e.javaClass.name}: ${e.message}")
            fail("wake failed: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            running = false
            runCatching { record?.stop() }
            record?.release()
        }
    }

    private fun fail(reason: String) {
        WakeDiag.stage(this, "fail(): $reason")
        running = false
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Wake listener error")
            .setContentText(reason)
            .setOngoing(false).build())
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    private fun onWake() {
        // This service runs in the isolated :wake process, where the accessibility
        // service instance does not exist. Hand the trigger to the main process,
        // which launches Muse from the accessibility service.
        sendBroadcast(Intent(this, BridgeReceiver::class.java).setAction(BridgeReceiver.WAKE))
    }

    override fun onDestroy() {
        WakeDiag.stage(this, "service onDestroy")
        running = false
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "wake-phrase"
        private const val NOTIF_ID = 4712
        private const val COOLDOWN_MS = 3_000L
        private const val CHUNK = 1280 // 80 ms at 16 kHz
        const val DEFAULT_THRESHOLD = 0.54f
        const val ACTION_STOP = "gg.neighbor.musedive.WAKE_STOP"
    }
}
