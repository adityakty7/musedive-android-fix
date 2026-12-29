// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.a11y

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive
import gg.neighbor.musedive.talk.TalkActivity
import gg.neighbor.musedive.talk.TalkTrigger

/**
 * MuseDive's hands and eyes on Android. It watches for payment windows and times the settle wait; reading and
 * acting happen in [AccessibilityPhone] when a Muse command asks for it. No accessibility button is requested:
 * on Nubia/RedMagic that flag makes Settings hide the service's Use switch (see accessibility_service_config.xml).
 */
class PilotAccessibilityService : AccessibilityService() {
    val cursor = MuseCursor(this)
    var bridge: gg.neighbor.musedive.bridge.Bridge? = null
        private set
    private var companionFace: MuseCompanion? = null
    @Volatile var lastEventMs: Long = 0
        private set


    override fun onServiceConnected() {
        super.onServiceConnected()
        PaymentStop.dismiss(this)
        current = this
        bridge?.stop()
        bridge = gg.neighbor.musedive.bridge.Bridge(this).also { it.start() }
        companionFace?.stop()
        companionFace = MuseCompanion(this).also { it.start() }
        lastEventMs = SystemClock.uptimeMillis()
        // Accessibility services are started by the system after a reboot and may start the link from the background.
        val prefs = museDive.prefs
        if (prefs.agreed.value && prefs.shouldRun && !MuseLinkService.running.value && !MuseLinkService.start(this, withMicrophone = false)) {
            // Android refused the background start: an accessibility service may open an activity, and the
            // invisible TalkActivity starts the link from the foreground.
            runCatching {
                startActivity(TalkTrigger.intent(this).putExtra(TalkActivity.EXTRA_START_ONLY, true))
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        lastEventMs = SystemClock.uptimeMillis()
        if (current === this && event != null) {
            trackWakeForeground(event)
        }
        if (current !== this || event == null || !PaymentStop.matches(event.eventType, event.packageName)) return
        // Preserve shouldRun so the owner can restart the link by re-enabling accessibility.
        disableSelf()
        clear()
        stopService(Intent(this, MuseLinkService::class.java))
        runCatching { PaymentStop.remind(this) }
    }

    private var lastWakeForegroundPkg: String? = null

    /**
     * Wake service pause signal: whether Muse is foreground, written
     * to a file the isolated :wake process can read. While Muse itself is in
     * the foreground the owner is talking to it, and the wake listener must
     * release the microphone instead of re-triggering on his own words
     * (test22: saying the name while dictating reopened Muse and killed the
     * recording). No unrelated package names are persisted; systemui is ignored so shade/keyboard
     * flicker does not flap the pause.
     */
    private fun trackWakeForeground(event: AccessibilityEvent) {
        // Assistant sheets can dismiss without a window-state change for the
        // app underneath, leaving a stale "Muse in foreground" that paused
        // wake listening forever (test24 single-use). Windows-changed events
        // re-read the active window's package so the signal unsticks.
        val pkg = when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> event.packageName?.toString()
            AccessibilityEvent.TYPE_WINDOWS_CHANGED ->
                runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
            else -> return
        } ?: return
        if (pkg == "com.android.systemui") return
        val signal = pkg.takeIf { it == gg.neighbor.musedive.bridge.WakeForeground.MUSE_PACKAGE }.orEmpty()
        if (signal == lastWakeForegroundPkg) return
        lastWakeForegroundPkg = signal
        gg.neighbor.musedive.bridge.WakeForeground.write(this, signal)
    }

    /**
     * Best-effort tap on a Muse UI button by label, for the wake action:
     * ACTION_ASSIST opens Muse's assistant surface but does not guarantee it
     * is listening or in a call, and there is no public intent for either.
     * Only acts while Muse is the active window; only exact labels are allowed. Returns the matched label, or null.
     */
    fun tapMuseButton(labels: List<String>): String? {
        val root = rootInActiveWindow ?: return null
        if (root.packageName?.toString() != gg.neighbor.musedive.bridge.WakeForeground.MUSE_PACKAGE) return null
        val nodes = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
        fun collect(node: android.view.accessibility.AccessibilityNodeInfo?) {
            if (node == null) return
            nodes.add(node)
            for (i in 0 until node.childCount) collect(node.getChild(i))
        }
        collect(root)
        for (label in labels) {
            for (node in nodes) {
                if (!node.isVisibleToUser || !node.isEnabled || node.isEditable) continue
                // Ignore message content. Prefer accessibility names and labeled buttons.
                val button = node.className?.toString()?.endsWith("Button") == true
                if (node.packageName?.toString() != gg.neighbor.musedive.bridge.WakeForeground.MUSE_PACKAGE) continue
                val hit = listOf(node.contentDescription, if (button) node.text else null).any {
                    it?.toString()?.trim()?.equals(label, ignoreCase = true) == true
                }
                if (!hit) continue
                var target = node
                var hops = 0
                while (!target.isClickable && hops++ < 2) target = target.parent ?: break
                if (target.isClickable && target.isVisibleToUser && target.isEnabled &&
                    target.packageName == root.packageName &&
                    target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                ) return label
            }
        }
        return null
    }

    override fun onInterrupt() = cursor.clear()

    override fun onUnbind(intent: Intent?): Boolean {
        clear()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clear()
        super.onDestroy()
    }

    private fun clear() {
        // No foreground signal from a dead service: clear it so a stale
        // "Muse in foreground" cannot pause wake listening forever.
        lastWakeForegroundPkg = null
        gg.neighbor.musedive.bridge.WakeForeground.write(this, "")
        bridge?.stop()
        bridge = null
        companionFace?.stop()
        companionFace = null
        cursor.clear()
        if (current === this) current = null
    }

    companion object {
        /** The connected service, or null while the owner has it turned off. */
        @Volatile var current: PilotAccessibilityService? = null
            private set
    }
}
