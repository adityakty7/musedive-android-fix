package gg.neighbor.musedive.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import gg.neighbor.musedive.a11y.PilotAccessibilityService

class BridgeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == WAKE_OFF) {
            context.getSharedPreferences("bridge", Context.MODE_PRIVATE).edit()
                .putBoolean("wake_enabled", false).commit()
            context.stopService(Intent(context, WakeWordService::class.java))
            WakeDiag.stage(context, "WAKE_OFF received")
            return
        }
        if (intent.action == WAKE) {
            // Wake phrase heard in the isolated :wake process; launch Muse here,
            // from the accessibility service when it is running. The owner's
            // wake_action setting decides what opens: the app, the assistant
            // ready for voice input (default), or a voice call. ACTION_ASSIST
            // is the public route to the default assistant's surface; there is
            // no public intent that starts Muse listening or in a call, so
            // voice/call then tap the matching Muse button via accessibility
            // (best effort, logged in WakeDiag).
            val settings = context.getSharedPreferences("bridge", Context.MODE_PRIVATE)
            if (settings.getBoolean("stopped", false) || !settings.getBoolean("wake_enabled",false)) return
            val launcher: Context = PilotAccessibilityService.current ?: context
            val action = context.getSharedPreferences("bridge", Context.MODE_PRIVATE)
                .getString("wake_action", "voice") ?: "voice"
            WakeDiag.stage(context, "wake action=$action")
            fun openApp() {
                context.packageManager.getLaunchIntentForPackage(WakeForeground.MUSE_PACKAGE)
                    ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ?.let { runCatching { launcher.startActivity(it) } }
            }
            if (action == "app") { openApp(); return }
            val assist = Intent(Intent.ACTION_ASSIST)
                .setPackage(WakeForeground.MUSE_PACKAGE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try { launcher.startActivity(assist) } catch (e: Exception) {
                WakeDiag.stage(context, "ACTION_ASSIST failed: ${e.javaClass.simpleName}; opening app")
                openApp()
            }
            val labels = if (action == "call") CALL_LABELS else VOICE_LABELS
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            val delays = listOf(250L, 500L, 850L, 1300L, 1900L, 2750L, 3900L, 5200L)
            delays.forEachIndexed { index, delay ->
                handler.postDelayed({
                    val prefs = context.getSharedPreferences("bridge", Context.MODE_PRIVATE)
                    if (prefs.getBoolean("stopped", false) || !prefs.getBoolean("wake_enabled", false) ||
                        prefs.getString("wake_action", "voice") != action) {
                        handler.removeCallbacksAndMessages(null)
                        return@postDelayed
                    }
                    val service = PilotAccessibilityService.current
                    val tapped = service?.let { runCatching { it.tapMuseButton(labels) }.getOrNull() }
                    if (tapped != null) {
                        WakeDiag.stage(context, "wake $action: tapped '$tapped'")
                        handler.removeCallbacksAndMessages(null)
                    } else if (index == delays.lastIndex) {
                        val reason = when {
                            service == null -> "enable accessibility for MuseDive Voice Test"
                            !WakeForeground.museInForeground(context) -> "Muse not detected in foreground"
                            else -> "button unavailable; tap manually"
                        }
                        WakeDiag.stage(context, "wake $action: $reason")
                    }
                }, delay)
            }
            return
        }
        val stopped = when (intent.action) {
            STOP -> true
            RESUME -> false
            else -> return
        }
        val bridge = PilotAccessibilityService.current?.bridge
        if (bridge != null) {
            bridge.setStopped(stopped)
        } else {
            context.getSharedPreferences("bridge", Context.MODE_PRIVATE).edit().putBoolean("stopped", stopped).commit()
            if (stopped) {
                // Stop must silence the microphone even when the bridge is not running.
                context.getSharedPreferences("bridge", Context.MODE_PRIVATE).edit().putBoolean("wake_enabled", false).commit()
                context.stopService(Intent(context, WakeWordService::class.java))
            }
        }
    }

    companion object {
        const val STOP = "gg.neighbor.musedive.bridge.STOP"
        const val RESUME = "gg.neighbor.musedive.bridge.RESUME"
        const val WAKE = "gg.neighbor.musedive.bridge.WAKE"
        const val WAKE_OFF = "gg.neighbor.musedive.bridge.WAKE_OFF"

        // Muse UI labels, English and Arabic, most specific first.
        private val VOICE_LABELS = listOf(
            "Voice input", "Voice message", "إدخال صوتي", "رسالة صوتية",
            "Mic", "Start voice input", "Start recording", "Record voice message", "Speak", "Dictate",
            "माइक", "माइक्रोफ़ोन", "बोलें", "वॉइस इनपुट", "आवाज़ से लिखें", "Talk", "تحدث", "Microphone", "ميكروفون",
        )
        private val CALL_LABELS = listOf(
            "Start voice call", "Voice call", "مكالمة صوتية", "اتصال صوتي", "Call",
        )
    }
}
