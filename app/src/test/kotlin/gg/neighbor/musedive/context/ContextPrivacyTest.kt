package gg.neighbor.musedive.context

import android.content.Context
import java.io.File
import gg.neighbor.musedive.bridge.WakeForeground
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ContextPrivacyTest {
    private val sources = listOf(ContextPrefs.NOTIFICATIONS, ContextPrefs.USAGE, ContextPrefs.FOREGROUND, ContextPrefs.STATE)

    @Test fun wakeForegroundNeverPersistsOtherAppNames() {
        val app = RuntimeEnvironment.getApplication()
        val file = File(app.filesDir, "wake-foreground.txt")
        // Values left behind by an old installation are not exposed.
        file.writeText("com.example.private")
        assertEquals("", WakeForeground.read(app))
        WakeForeground.write(app, "com.example.private")
        assertEquals("", file.readText())
        WakeForeground.write(app, WakeForeground.MUSE_PACKAGE)
        assertTrue(WakeForeground.museInForeground(app))
    }

    @Test fun priorOptInAndNewOptInCannotEnableCollectionOrUpload() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("context", Context.MODE_PRIVATE).edit().apply {
            putBoolean("opt_in_v2", true)
            putBoolean("upload_enabled", true)
            sources.forEach { putBoolean(it, true) }
            commit()
        }
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putBoolean("disclosure_agreed", true).commit()
        app.getSharedPreferences("bridge", Context.MODE_PRIVATE).edit()
            .putBoolean("stopped", false).commit()

        fun assertDisabled() {
            assertFalse(ContextPrefs.optedIn(app))
            assertFalse(ContextPrefs.uploadEnabled(app))
            assertFalse(ContextPrefs.uploadAllowed(app))
            sources.forEach {
                assertFalse(ContextPrefs.enabled(app, it))
                assertFalse(ContextPrefs.collecting(app, it))
                assertFalse(ContextCollector.record(app, it, "test", body = "synthetic"))
            }
        }

        assertDisabled()
        ContextPrefs.setOptedIn(app, true)
        ContextPrefs.setAll(app, true)
        ContextPrefs.setUploadEnabled(app, true)
        sources.forEach { ContextPrefs.setEnabled(app, it, true) }
        assertDisabled()
    }
}
