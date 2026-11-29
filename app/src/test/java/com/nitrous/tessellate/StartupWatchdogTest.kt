package com.nitrous.tessellate

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.registry.AndroidContentAssetSource
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.ui.BitmapFontRenderer
import com.nitrous.tessellate.ui.UiLayoutLoader
import com.nitrous.tessellate.watchdog.StartupWatchdog
import com.nitrous.tessellate.watchdog.WatchdogIssue
import com.nitrous.tessellate.watchdog.WatchdogIssueKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StartupWatchdogTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        cleanStartupFiles()
    }

    @After
    fun tearDown() {
        cleanStartupFiles()
    }

    private fun cleanStartupFiles() {
        val settingsFile = SettingsManager.resolveSettingsFile(context)
        settingsFile.delete()
        File(settingsFile.parentFile, "${settingsFile.name}.bak").delete()
        File(settingsFile.parentFile, "${settingsFile.name}.tmp").delete()

        val cborFile = AndroidContentAssetSource(context).getCborCacheFile()
        if (cborFile != null) {
            cborFile.delete()
            File(cborFile.parentFile, "${cborFile.name}.bak").delete()
            File(cborFile.parentFile, "${cborFile.name}.tmp").delete()
        }

        File(context.filesDir, UiLayoutLoader.LAYOUT_FILE_NAME).delete()
        File(context.filesDir, BitmapFontRenderer.FONT_CONFIG_RELATIVE_PATH).delete()
    }

    @Test
    fun `healthy startup keeps watchdog overlay hidden`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertFalse("Watchdog overlay should remain hidden on clean startup", activity.watchdogOverlay.isVisible)
        controller.pause().stop().destroy()
    }

    @Test
    fun `malformed settings json immediately opens TESSELLATE FROZE dialog and Replace restores repaired values`() {
        val settingsFile = SettingsManager.resolveSettingsFile(context)
        settingsFile.parentFile?.mkdirs()
        // Partially broken JSON: fov is valid (92.0), renderDistance is invalid string ("broken_value")
        settingsFile.writeText(
            """
            {
              "fov": 92.0,
              "renderDistance": "broken_value",
              "viewBobbing": false
            }
            """.trimIndent()
        )

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Watchdog overlay must open immediately when settings.json is malformed", activity.watchdogOverlay.isVisible)
        assertEquals("TESSELLATE FROZE", activity.watchdogOverlay.titleText.text.toString())
        assertEquals(
            "File: ../../files/settings.json\nWas MALFORMED",
            activity.watchdogOverlay.messageText.text.toString()
        )
        assertEquals("Replace", activity.watchdogOverlay.replaceButton.text.toString())
        assertEquals(
            "Replace with repaired version or default settings",
            activity.watchdogOverlay.replaceCaptionText.text.toString()
        )
        assertEquals("Close", activity.watchdogOverlay.closeButton.text.toString())
        assertEquals("Closes app", activity.watchdogOverlay.closeCaptionText.text.toString())

        // Tapping Replace should repair the file, salvage valid fields, and dismiss the overlay
        activity.watchdogOverlay.replaceButton.performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertFalse("Watchdog overlay should dismiss after Replace repairs settings.json", activity.watchdogOverlay.isVisible)
        val engine = activity.surfaceView!!.engine
        assertEquals(92.0f, engine.currentSettings.fov, 1e-4f)
        assertEquals(GameSettings().renderDistance, engine.currentSettings.renderDistance)
        assertFalse(engine.currentSettings.viewBobbing)

        val validationAfter = SettingsManager(context).inspectSettingsFile()
        assertTrue(
            "Repaired settings.json on disk must pass strict validation",
            validationAfter is SettingsManager.SettingsValidationResult.Valid
        )

        controller.pause().stop().destroy()
    }

    @Test
    fun `unparseable settings json replaces with default settings when Replace is clicked`() {
        val settingsFile = SettingsManager.resolveSettingsFile(context)
        settingsFile.parentFile?.mkdirs()
        settingsFile.writeText("{not_valid_json_at_all!!!")

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue(activity.watchdogOverlay.isVisible)
        assertTrue(activity.watchdogOverlay.messageText.text.toString().contains("../../files/settings.json"))
        assertTrue(activity.watchdogOverlay.messageText.text.toString().contains("Was MALFORMED"))

        activity.watchdogOverlay.replaceButton.performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertFalse(activity.watchdogOverlay.isVisible)
        val reloaded = SettingsManager(context).inspectSettingsFile()
        assertTrue(reloaded is SettingsManager.SettingsValidationResult.Valid)
        assertEquals(GameSettings(), (reloaded as SettingsManager.SettingsValidationResult.Valid).settings)

        controller.pause().stop().destroy()
    }

    @Test
    fun `Close button on TESSELLATE FROZE dialog closes the app`() {
        val settingsFile = SettingsManager.resolveSettingsFile(context)
        settingsFile.parentFile?.mkdirs()
        settingsFile.writeText("") // 0-byte empty malformed settings file

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue(activity.watchdogOverlay.isVisible)

        activity.watchdogOverlay.closeButton.performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Clicking Close must finish the activity", activity.isFinishing)
    }

    @Test
    fun `loading freeze timer triggers TESSELLATE FROZE when no first frame arrives before timeout`() {
        val engine = TessellateEngine(context)
        val detectedIssues = mutableListOf<WatchdogIssue>()
        val watchdog = StartupWatchdog(
            context = context,
            engine = engine,
            freezeTimeoutMs = 250L,
            onIssueDetected = { issue -> detectedIssues.add(issue) }
        )

        watchdog.start()
        assertTrue("Should not trigger freeze before timeout when files are valid", detectedIssues.isEmpty())

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300L))
        assertEquals(1, detectedIssues.size)
        assertEquals(WatchdogIssueKind.STARTUP_FREEZE, detectedIssues[0].kind)
        assertEquals("TESSELLATE FROZE", detectedIssues[0].title)

        // When first frame renders cleanly, a fresh watchdog cancels its timer and stays quiet
        val detectedAfterFrame = mutableListOf<WatchdogIssue>()
        val healthyWatchdog = StartupWatchdog(
            context = context,
            engine = engine,
            freezeTimeoutMs = 250L,
            onIssueDetected = { issue -> detectedAfterFrame.add(issue) }
        )
        healthyWatchdog.start()
        engine.onSurfaceChanged(1280, 720)
        engine.onDrawFrame()
        healthyWatchdog.notifyFirstFrameRendered()

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350L))
        assertTrue("Watchdog timer must disarm once first frame renders", detectedAfterFrame.isEmpty())

        watchdog.dispose()
        healthyWatchdog.dispose()
        engine.onDestroy()
    }

    @Test
    fun `corrupted cbor registry cache is detected and cleared on Replace`() {
        val cborFile = requireNotNull(AndroidContentAssetSource(context).getCborCacheFile())
        cborFile.parentFile?.mkdirs()
        cborFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x7F))

        val engine = TessellateEngine(context)
        val issue = StartupWatchdog.inspectStartupFiles(context, engine.settingsManager)
        assertNotNull("Corrupt data.cbor should be flagged by watchdog", issue)
        assertEquals(WatchdogIssueKind.MALFORMED_CBOR_CACHE, issue!!.kind)
        assertEquals("Was MALFORMED", issue.statusLine)

        val repaired = StartupWatchdog.applyReplacementRepair(context, engine, issue)
        assertTrue("Cache rebuild repair should succeed", repaired)

        val postRepairIssue = StartupWatchdog.inspectStartupFiles(context, engine.settingsManager)
        assertNull("After Replace, startup files must pass cleanly", postRepairIssue)

        engine.onDestroy()
    }
}
