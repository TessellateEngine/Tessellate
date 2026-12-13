package com.nitrous.tessellate

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.logging.TessellateLogcatReader
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingControlType
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.settings.VanillaSettingsRegistrar
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd028cLoggingAndSharingTest {

    private lateinit var context: Context
    private lateinit var baseFilesDir: File
    private lateinit var logsDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        baseFilesDir = WorldSaveManager.getBaseFilesDir(context)
        logsDir = File(baseFilesDir, TessellateLogcatReader.LOGS_DIR_NAME)
        cleanFiles()
    }

    @After
    fun tearDown() {
        cleanFiles()
    }

    private fun cleanFiles() {
        logsDir.deleteRecursively()
        SettingsManager.resolveSettingsFile(context).delete()
        File(baseFilesDir, "settings.json.tmp").delete()
        File(baseFilesDir, "settings.json.bak").delete()
    }

    private fun awaitJob(job: Job, timeoutMs: Long = 5000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!job.isCompleted && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(5)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Expected Job to complete within ${timeoutMs}ms", job.isCompleted)
    }

    private fun awaitLastSave(engine: TessellateEngine) {
        engine.settingsManager.lastSaveJob?.let { awaitJob(it) }
    }

    private fun tapAt(engine: TessellateEngine, x: Float, y: Float, t0: Long = SystemClock.uptimeMillis()) {
        val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, x, y, 0)
        assertTrue(engine.onTouchEvent(down))
        down.recycle()
        val up = MotionEvent.obtain(t0, t0 + 25, MotionEvent.ACTION_UP, x, y, 0)
        assertTrue(engine.onTouchEvent(up))
        up.recycle()
    }

    @Test
    fun `logcat command, threadtime tag filter, verbose toggle, and bounded ring buffer behave accurately`() {
        assertEquals(
            listOf("logcat", "-v", "threadtime", "-T", "1"),
            TessellateLogcatReader.LOGCAT_COMMAND.toList()
        )

        val streamText = buildString {
            appendLine("--------- beginning of main")
            appendLine("12-13 10:19:01.001  1000  1001 E AudioFlinger: ignore audio noise")
            appendLine("12-13 10:19:01.002  1000  1002 D NotTessellate: ignore non-prefix tag")
            appendLine("12-13 10:19:01.003  1000  1003 V Tessellate.Engine: hidden verbose boot line")
            appendLine("12-13 10:19:01.004  1000  1004 I Tessellate.Engine: Engine initialized")
            appendLine("12-13 10:19:01.005  1000  1005 W ModLoader.Registry : Missing dependency mod_b")
            appendLine("12-13 10:19:01.006  1000  1006 D ModLoader: Loaded example_mod")
        }

        val finishedLatch = CountDownLatch(1)
        val fakeProcess = object : Process() {
            private val input = ByteArrayInputStream(streamText.toByteArray(Charsets.UTF_8))
            override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
            override fun getInputStream(): InputStream = input
            override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
            override fun waitFor(): Int = 0
            override fun exitValue(): Int = 0
            override fun destroy() {
                finishedLatch.countDown()
            }
        }

        val reader = TessellateLogcatReader(
            initialCapacity = 500,
            initialVerboseLogging = false,
            processFactory = { fakeProcess }
        )
        reader.start()
        assertTrue("Reader should consume fake process stream cleanly", finishedLatch.await(3, TimeUnit.SECONDS))

        // Wait briefly for readLoop finally block to settle
        val deadline = System.currentTimeMillis() + 1000L
        while (reader.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5)
        }

        val nonVerboseLines = reader.snapshotLines()
        assertEquals(3, nonVerboseLines.size)
        assertTrue(nonVerboseLines[0].contains("Tessellate.Engine: Engine initialized"))
        assertTrue(nonVerboseLines[1].contains("ModLoader.Registry"))
        assertTrue(nonVerboseLines[2].contains("ModLoader: Loaded example_mod"))

        // Verbose lines accepted only when verboseLoggingEnabled = true
        reader.verboseLoggingEnabled = true
        assertTrue(reader.ingestLogcatLine("12-13 10:19:02.000  1000  1007 V ModLoader.Lua: Verbose Lua trace"))
        assertFalse(reader.ingestLogcatLine("12-13 10:19:02.001  1000  1007 I ActivityManager: System line"))
        assertEquals(4, reader.size())
        assertTrue(reader.snapshotLines().last().contains("Verbose Lua trace"))

        // Ring buffer wraparound and dynamic capacity shrink
        reader.clear()
        reader.bufferCapacity = 150
        for (i in 1..220) {
            assertTrue(reader.ingestLogcatLine("12-13 10:19:03.${String.format("%03d", i)}  1000  1008 D Tessellate.Loop: tick $i"))
        }
        assertEquals(150, reader.size())
        assertTrue(reader.snapshotLines().first().contains("tick 71"))
        assertTrue(reader.snapshotLines().last().contains("tick 220"))

        reader.bufferCapacity = 100
        assertEquals(100, reader.size())
        assertTrue(reader.snapshotLines().first().contains("tick 121"))
    }

    @Test
    fun `debug options logging slider and verbose toggle update live reader and persist across restart`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        engine.onSurfaceChanged(1920, 1080)
        try {
            assertEquals(500, engine.currentSettings.logcatBufferSize)
            assertFalse(engine.currentSettings.enableVerboseLogging)
            assertEquals(500, engine.logcatReader.bufferCapacity)
            assertFalse(engine.logcatReader.verboseLoggingEnabled)

            assertTrue(engine.settingsRegistry.setValue("tessellate:enable_debug_options", true).isValid)
            engine.setAppState(AppState.DEBUG_OPTIONS)

            val screen = engine.uiRenderer.settingsScreen
            screen.selectCategory(VanillaSettingsRegistrar.CAT_DEBUG_LOGGING)
            val rows = screen.getVisibleRows()

            val bufferRow = rows.firstOrNull { it.definition.id == "tessellate:debug_logcat_buffer_size" }
            assertNotNull("Logcat Buffer Size slider must exist in Debug Options -> Logging", bufferRow)
            assertEquals(SettingControlType.SLIDER, bufferRow!!.definition.controlType)
            assertEquals("Logcat Buffer Size", bufferRow.definition.label)
            assertEquals(100.0, bufferRow.definition.min!!, 1e-6)
            assertEquals(5000.0, bufferRow.definition.max!!, 1e-6)

            val verboseRow = rows.firstOrNull { it.definition.id == "tessellate:debug_verbose_logging" }
            assertNotNull("Enable Verbose Logging toggle must exist in Debug Options -> Logging", verboseRow)
            assertEquals(SettingControlType.TOGGLE, verboseRow!!.definition.controlType)
            assertEquals("Enable Verbose Logging", verboseRow.definition.label)
            assertEquals("OFF", verboseRow.actionButton!!.label)

            // Tap + on Logcat Buffer Size slider (step = 100 -> 500 -> 600)
            tapAt(engine, bufferRow.plusButton!!.rect.centerX(), bufferRow.plusButton!!.rect.centerY())
            assertEquals(600, engine.currentSettings.logcatBufferSize)
            assertEquals(600, engine.logcatReader.bufferCapacity)

            // Adjust to 2400 via registry and toggle Enable Verbose Logging ON via UI tap
            assertTrue(engine.settingsRegistry.setValue("tessellate:debug_logcat_buffer_size", 2400.0).isValid)
            val updatedVerboseRow = screen.getVisibleRows().first { it.definition.id == "tessellate:debug_verbose_logging" }
            tapAt(engine, updatedVerboseRow.actionButton!!.rect.centerX(), updatedVerboseRow.actionButton!!.rect.centerY())
            awaitLastSave(engine)

            assertEquals(2400, engine.currentSettings.logcatBufferSize)
            assertEquals(2400, engine.logcatReader.bufferCapacity)
            assertTrue(engine.currentSettings.enableVerboseLogging)
            assertTrue(engine.logcatReader.verboseLoggingEnabled)
        } finally {
            engine.onDestroy()
            engine.worldScene.destroySession()
        }

        val restarted = TessellateEngine(context)
        awaitJob(restarted.initialSettingsLoadJob)
        try {
            assertEquals(2400, restarted.currentSettings.logcatBufferSize)
            assertEquals(2400, restarted.logcatReader.bufferCapacity)
            assertTrue(restarted.currentSettings.enableVerboseLogging)
            assertTrue(restarted.logcatReader.verboseLoggingEnabled)
        } finally {
            restarted.onDestroy()
            restarted.worldScene.destroySession()
        }
    }

    @Test
    fun `tapping Share Logs in ModsScreen writes tessellate_logs txt and launches FileProvider ACTION_SEND chooser`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        engine.onSurfaceChanged(1920, 1080)
        try {
            engine.logcatReader.clear()
            assertTrue(
                engine.logcatReader.ingestLogcatLine(
                    "12-13 10:20:00.123  2000  2001 I Tessellate.Engine: Booted world"
                )
            )
            assertTrue(
                engine.logcatReader.ingestLogcatLine(
                    "12-13 10:20:00.456  2000  2002 W ModLoader.Scanner: Sample mod warning"
                )
            )

            var capturedChooser: Intent? = null
            engine.shareLogsIntentLauncher = { intent ->
                capturedChooser = intent
                true
            }

            engine.setAppState(AppState.MODS)
            val modsScreen = engine.uiRenderer.modsScreen
            val shareBtn = modsScreen.currentSnapshot.shareLogsButton
            assertEquals("Share Logs", shareBtn.label)

            tapAt(engine, shareBtn.rect.centerX(), shareBtn.rect.centerY())

            val expectedFile = File(baseFilesDir, "logs/tessellate_logs.txt")
            assertTrue("tessellate_logs.txt must be written to files/logs/", expectedFile.isFile)
            val fileText = expectedFile.readText(Charsets.UTF_8)
            assertTrue(fileText.contains("Booted world"))
            assertTrue(fileText.contains("Sample mod warning"))

            assertNotNull("Share Logs must emit a chooser Intent", capturedChooser)
            assertEquals(Intent.ACTION_CHOOSER, capturedChooser!!.action)
            assertEquals("Share Logs", capturedChooser!!.getCharSequenceExtra(Intent.EXTRA_TITLE)?.toString())

            @Suppress("DEPRECATION")
            val sendIntent = capturedChooser!!.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            assertNotNull("Chooser must wrap an ACTION_SEND Intent", sendIntent)
            assertEquals(Intent.ACTION_SEND, sendIntent!!.action)
            assertEquals("text/plain", sendIntent.type)
            assertTrue((sendIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

            @Suppress("DEPRECATION")
            val streamUri = sendIntent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            assertNotNull("EXTRA_STREAM must hold the FileProvider URI", streamUri)
            assertEquals("content", streamUri!!.scheme)
            assertEquals("${context.packageName}.fileprovider", streamUri.authority)

            val resolvedUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                expectedFile
            )
            assertEquals(resolvedUri, streamUri)

            // Verify ContentResolver can read the exported log contents via the FileProvider URI
            val readBack = context.contentResolver.openInputStream(streamUri)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
            assertEquals(fileText, readBack)

            // Sanity: GameSettings defaults stay unchanged if settings corrupted
            assertEquals(500, GameSettings().logcatBufferSize)
        } finally {
            engine.onDestroy()
            engine.worldScene.destroySession()
        }
    }
}
