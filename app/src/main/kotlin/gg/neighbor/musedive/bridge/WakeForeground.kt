package gg.neighbor.musedive.bridge

import android.content.Context
import java.io.File

/**
 * Foreground package signal for the wake service. The accessibility service
 * (main process) writes only whether Muse is the foreground app to a private file on
 * every window-state change; WakeWordService (:wake process) reads it.
 * A file, not SharedPreferences or a broadcast, for the same reason as
 * WakeDiag: prefs are cached per process, and starting a service in the
 * isolated process from the background is restricted. Other app package
 * names, window text, and screen content are never stored.
 */
object WakeForeground {
    const val MUSE_PACKAGE = "com.facebook.aura"

    private fun file(context: Context) = File(context.filesDir, "wake-foreground.txt")

    @Synchronized
    fun write(context: Context, pkg: String) {
        runCatching { file(context).writeText(if (pkg == MUSE_PACKAGE) MUSE_PACKAGE else "") }
    }

    fun read(context: Context): String =
        runCatching { file(context).readText().trim().takeIf { it == MUSE_PACKAGE }.orEmpty() }.getOrDefault("")

    fun museInForeground(context: Context): Boolean = read(context) == MUSE_PACKAGE
}
