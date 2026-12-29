package gg.neighbor.musedive.bridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.widget.*
import androidx.core.content.ContextCompat
import gg.neighbor.musedive.a11y.PilotAccessibilityService

class BridgeActivity : Activity() {
    @Volatile private var capturing = false
    override fun onPause() {
        capturing = false
        super.onPause()
    }
    @android.annotation.SuppressLint("MissingPermission")
    private fun example(prompt: TextView): List<FloatArray> {
        val mono = android.media.AudioFormat.CHANNEL_IN_MONO
        val pcm = android.media.AudioFormat.ENCODING_PCM_16BIT
        val mic = android.media.AudioRecord(android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
            16000, mono, pcm, maxOf(16000, android.media.AudioRecord.getMinBufferSize(16000, mono, pcm)))
        val buf = ShortArray(38400)
        try {
            check(capturing)
            mic.startRecording()
            runOnUiThread { prompt.text = "Say Hey Nova once now, then pause." }
            var offset = 0
            while (offset < buf.size && capturing) {
                val n = mic.read(buf, offset, minOf(640, buf.size-offset))
                check(n > 0) { "Microphone unavailable" }
                offset += n
            }
            check(capturing) { "Training cancelled" }
            return Nova.extract(buf)
        } finally {
            buf.fill(0)
            mic.release()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("bridge", Context.MODE_PRIVATE)
        val url = EditText(this).apply { hint = "Worker URL (https://...)"; setText(prefs.getString("url", "")) }
        val key = EditText(this).apply {
            hint = "PHONE_KEY"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(runCatching { SecureKeyStore.read(this@BridgeActivity) }.getOrDefault(""))
        }
        val state = TextView(this)
        fun show(stopped: Boolean = prefs.getBoolean("stopped", false)) {
            val wake = if (prefs.getBoolean("wake_enabled", false)) "\nListening enabled." else "\nListening off."
            state.text = "Status: " + prefs.getString("status", "not configured") +
                (if (stopped) "\nPaused. Tap Resume to allow phone control." else "") + wake +
                "\n" + WakeDiag.summary(this@BridgeActivity)
        }
        val save = Button(this).apply {
            text = "Save and connect"
            setOnClickListener {
                prefs.edit().putString("url", url.text.toString()).commit()
                SecureKeyStore.write(this@BridgeActivity, key.text.toString())
                val service = PilotAccessibilityService.current
                if (service == null) state.text = "Saved. Enable accessibility for MuseDive Voice Test." else service.bridge?.start()
            }
        }
        val refresh = Button(this).apply {
            text = "Refresh status"
            setOnClickListener {
                show()
                // Ask the Worker itself (PHONE_KEY route), not only local state.
                val base = url.text.toString().trim().trimEnd('/')
                val k = runCatching { SecureKeyStore.read(this@BridgeActivity) }.getOrDefault("")
                if (base.startsWith("https://") && k.isNotEmpty()) {
                    Thread {
                        val text = runCatching {
                            val conn = java.net.URL("$base/phone-status").openConnection() as java.net.HttpURLConnection
                            conn.setRequestProperty("Authorization", "Bearer $k")
                            conn.connectTimeout = 5000; conn.readTimeout = 5000
                            "Worker: " + conn.inputStream.bufferedReader().readText()
                        }.getOrElse { "Worker check failed: ${it.javaClass.simpleName}" }
                        runOnUiThread { state.text = state.text.toString() + "\n" + text }
                    }.start()
                }
            }
        }
        // Same switch as the notification, for when notifications are off or dismissed.
        fun control(label: String, action: String) = Button(this).apply {
            text = label
            setOnClickListener {
                sendBroadcast(Intent(this@BridgeActivity, BridgeReceiver::class.java).setAction(action))
                show(stopped = action == BridgeReceiver.STOP) // the broadcast is handled later
            }
        }
        val halt = control("Pause phone control", BridgeReceiver.STOP)
        val profile = java.io.File(noBackupFilesDir, "nova.dat")
        val examples = mutableListOf<List<FloatArray>>()
        val tip = TextView(this).apply {
            text = if (profile.isFile) "Hey Nova is trained on this phone." else
                "Train Hey Nova in a quiet room. Tap Train three times, saying it once per prompt. Only patterns are saved on this phone."
        }
        val forget = Button(this).apply {
            text = "Forget voice samples"
            setOnClickListener {
                if (capturing) return@setOnClickListener
                prefs.edit().putBoolean("wake_enabled", false).commit()
                stopService(Intent(this@BridgeActivity, WakeWordService::class.java))
                examples.clear()
                tip.text = if (!profile.exists() || profile.delete()) "Samples cleared." else "Unable to erase profile."
            }
        }
        val train = Button(this).apply {
            text = "Train Hey Nova"
            setOnClickListener {
                if (prefs.getBoolean("wake_enabled", false)) {
                    tip.text = "Tap Stop listening before training."
                    return@setOnClickListener
                }
                if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 4714)
                    tip.text = "After granting microphone access, tap Train again."
                    return@setOnClickListener
                }
                isEnabled = false
                capturing = true
                tip.text = "Get ready…"
                kotlin.concurrent.thread {
                    val result = runCatching { example(tip) }
                    runOnUiThread {
                        isEnabled = true
                        if (!capturing || isDestroyed) return@runOnUiThread
                        capturing = false
                        tip.text = result.mapCatching { sample ->
                            require(examples.isEmpty() || examples.any { Nova.similarity(it,sample) >= .40 }) {
                                "That sounded different. Tap Train and repeat Hey Nova."
                            }
                            if (examples.size == 2) {
                                Nova.save(profile,examples + listOf(sample))
                                examples.clear()
                                "3/3 saved locally. Tap Start listening."
                            } else {
                                examples.add(sample)
                                "${examples.size}/3 recorded. Tap Train again."
                            }
                        }.getOrElse { it.message ?: "Try training again." }
                    }
                }
            }
        }
        val wakeOn = Button(this).apply {
            text = "Start listening: Hey Nova"
            setOnClickListener {
                if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 4714)
                    state.text = "Grant microphone access and tap Start listening again."
                    return@setOnClickListener
                }
                if (prefs.getBoolean("stopped", false)) {
                    state.text = "Tap Resume first."
                    return@setOnClickListener
                }
                if (capturing || !profile.isFile || examples.isNotEmpty()) {
                    tip.text = "Complete three training samples first."
                    return@setOnClickListener
                }
                WakeDiag.reset(this@BridgeActivity)
                prefs.edit().putBoolean("wake_enabled", true)
                    .putString("wake_status", "starting").commit()
                // The wake service runs in its own process; even a native crash there
                // must leave this screen open with the error visible.
                runCatching {
                    ContextCompat.startForegroundService(
                        this@BridgeActivity, Intent(this@BridgeActivity, WakeWordService::class.java))
                    state.text = "Starting wake listener. Tap Refresh status in a few seconds."
                }.onFailure { state.text = "Listener error: ${it.javaClass.simpleName}: ${it.message}" }
            }
        }
        // What the wake phrase does: open the app, open the assistant ready
        // for voice input, or open a voice call. Default: voice.
        val wakeAction = Button(this).apply {
            fun label() = "When I say Hey Nova: " + when (prefs.getString("wake_action", "voice")) {
                "app" -> "Open Muse"
                "call" -> "Start voice call"
                else -> "Open assistant and try microphone"
            }
            text = label()
            setOnClickListener {
                val next = when (prefs.getString("wake_action", "voice")) {
                    "voice" -> "call"
                    "call" -> "app"
                    else -> "voice"
                }
                prefs.edit().putString("wake_action", next).commit()
                text = label()
            }
        }
        // Wake sensitivity: threshold file the :wake process re-reads every
        // few seconds (prefs are per-process cached, a file is not).
        val wakeThreshold = Button(this).apply {
            fun current() = runCatching {
                java.io.File(filesDir, "wake-threshold.txt").readText().trim().toFloat()
            }.getOrDefault(0.54f)
            fun label() = "Sensitivity: " + when {
                current() < 0.40f -> "Extra high (more false triggers)"
                current() <= 0.48f -> "High (more accidental activations)"
                current() >= 0.63f -> "Low (fewer accidental activations)"
                else -> "Medium"
            }
            text = label()
            setOnClickListener {
                val next = when {
                    current() < 0.40f -> 0.54f
                    current() <= 0.48f -> 0.37f
                    current() >= 0.63f -> 0.45f
                    else -> 0.65f
                }
                runCatching { java.io.File(filesDir, "wake-threshold.txt").writeText(next.toString()) }
                text = label()
            }
        }
        val wakeOff = Button(this).apply {
            text = "Stop listening"
            setOnClickListener {
                prefs.edit().putBoolean("wake_enabled", false).commit()
                stopService(Intent(this@BridgeActivity, WakeWordService::class.java))
                state.text = "Listening stopped."
            }
        }
        val resume = control("Resume", BridgeReceiver.RESUME)
        val diagnose = Button(this).apply {
            text = "Copy wake diagnostics"
            setOnClickListener {
                Thread {
                    val report = WakeDiag.report(this@BridgeActivity)
                    runOnUiThread {
                        val cm = getSystemService(android.content.ClipboardManager::class.java)
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("wake-diag", report))
                        state.text = "Diagnostics copied. Review before sharing.\n" +
                            WakeDiag.summary(this@BridgeActivity)
                    }
                }.start()
            }
        }
        setContentView(ScrollView(this).apply {
            addView(LinearLayout(this@BridgeActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(48, 160, 48, 48)
                listOf(url, key, save, refresh, halt, resume, tip, train, wakeOn, wakeAction, wakeThreshold, wakeOff, forget, diagnose, state).forEach { addView(it) }
            })
        })
        // The listener does not survive a reboot or a process kill; opening this screen restores it.
        // It runs in the isolated :wake process and this call is guarded, so a wake
        // failure can never close the Bridge screen (the test17 regression).
        if (prefs.getBoolean("wake_enabled", false) && !prefs.getBoolean("stopped", false) &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) runCatching {
            ContextCompat.startForegroundService(this, Intent(this, WakeWordService::class.java))
        }.onFailure {
            prefs.edit().putString("wake_status", "start failed: ${it.javaClass.simpleName}").apply()
        }
        show()
    }
}
