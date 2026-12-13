package com.nitrous.tessellate

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.modding.ModConfigStore
import com.nitrous.tessellate.modding.ModRegistry
import com.nitrous.tessellate.modding.ModScanner
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.ui.ModConfigControlKind
import kotlinx.coroutines.Job
import org.json.JSONObject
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd028bModMenuUiTest {

    private lateinit var context: Context
    private lateinit var baseFilesDir: File
    private lateinit var modsDir: File
    private lateinit var modsConfigDir: File
    private lateinit var modsStateFile: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        baseFilesDir = WorldSaveManager.getBaseFilesDir(context)
        modsDir = File(baseFilesDir, ModScanner.MODS_DIR_NAME)
        modsConfigDir = File(baseFilesDir, ModConfigStore.MODS_CONFIG_DIR_NAME)
        modsStateFile = File(baseFilesDir, ModRegistry.MODS_STATE_FILE_NAME)
        cleanSandbox()
    }

    @After
    fun tearDown() {
        cleanSandbox()
    }

    private fun cleanSandbox() {
        modsDir.deleteRecursively()
        modsConfigDir.deleteRecursively()
        modsStateFile.delete()
        File(baseFilesDir, "${ModRegistry.MODS_STATE_FILE_NAME}.tmp").delete()
        File(baseFilesDir, "settings.json").delete()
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

    private fun makeTinyPngBytes(color: Int): ByteArray {
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun writeZipMod(archiveFile: File, entries: Map<String, ByteArray>) {
        archiveFile.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(archiveFile)).use { zos ->
            for ((path, content) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content)
                zos.closeEntry()
            }
        }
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
    fun `main menu Mods button navigates to split screen and bottom bar Back and Open Mods Folder work`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        engine.onSurfaceChanged(1920, 1080)
        try {
            assertEquals(AppState.MENU, engine.currentAppState)
            val modsBtn = engine.uiRenderer.modsButton
            assertEquals("Mods", modsBtn.label)
            assertTrue(modsBtn.rect.height() >= 48f)

            tapAt(engine, modsBtn.rect.centerX(), modsBtn.rect.centerY())
            assertEquals(AppState.MODS, engine.currentAppState)

            val snap = engine.uiRenderer.modsScreen.currentSnapshot
            assertTrue(snap.leftPanelRect.width() > 200f)
            assertTrue(snap.rightPanelRect.width() > 300f)
            assertTrue(snap.leftPanelRect.right < snap.rightPanelRect.left)
            assertEquals("Back", snap.backButton.label)
            assertEquals("Open Mods Folder", snap.openModsFolderButton.label)
            assertEquals("Share Logs", snap.shareLogsButton.label)
            assertTrue(snap.backButton.rect.height() >= 48f)
            assertTrue(snap.openModsFolderButton.rect.height() >= 48f)
            assertTrue(snap.shareLogsButton.rect.height() >= 48f)

            var capturedIntent: Intent? = null
            engine.modsFolderIntentLauncher = { intent ->
                capturedIntent = intent
                true
            }
            tapAt(engine, snap.openModsFolderButton.rect.centerX(), snap.openModsFolderButton.rect.centerY())
            assertNotNull(capturedIntent)
            assertEquals(Intent.ACTION_VIEW, capturedIntent!!.action)
            assertTrue(capturedIntent!!.dataString.orEmpty().contains("files%2Fmods"))

            tapAt(engine, snap.backButton.rect.centerX(), snap.backButton.rect.centerY())
            assertEquals(AppState.MENU, engine.currentAppState)
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `left panel shows icons, desaturated disabled state, red error badge, and real-time search by name or author`() {
        ModScanner.ensureModsDirectory(modsDir)

        // 1. Folder mod with icon.png + config.json
        val folderDir = File(modsDir, "alpha_tools").apply { mkdirs() }
        File(folderDir, "manifest.yml").writeText(
            """
            id: alpha_tools
            name: Alpha Tools
            version: 1.4.2
            author: AliceWonder
            description: Handy building tools for Tessellate.
            links:
              homepage: https://example.com/alpha
              unsafe: javascript:alert(1)
            """.trimIndent()
        )
        File(folderDir, "icon.png").writeBytes(makeTinyPngBytes(Color.CYAN))

        // 2. Zip mod with custom icon path (disabled in mods_state.json)
        writeZipMod(
            File(modsDir, "beta_shaders.zip"),
            mapOf(
                "manifest.yml" to """
                    id: beta_shaders
                    name: Beta Shaders
                    version: 2.1.0
                    author: BobGraphics
                    icon: assets/shader_icon.png
                    description: Crisp retro shader tweaks.
                """.trimIndent().toByteArray(Charsets.UTF_8),
                "assets/shader_icon.png" to makeTinyPngBytes(Color.MAGENTA)
            )
        )
        modsStateFile.writeText("""{"beta_shaders": false}""")

        // 3. Tmod with missing dependency
        writeZipMod(
            File(modsDir, "gamma_addon.tmod"),
            mapOf(
                "manifest.yml" to """
                    id: gamma_addon
                    name: Gamma Addon
                    version: 0.5.0
                    author: CharlieDev
                    description: Extends missing core library.
                    dependencies:
                      - beta_shaders
                """.trimIndent().toByteArray(Charsets.UTF_8)
            )
        )

        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        engine.onSurfaceChanged(1920, 1080)
        try {
            engine.openModsScreen()
            val screen = engine.uiRenderer.modsScreen
            var snap = screen.currentSnapshot
            assertEquals(3, snap.rows.size)

            val alphaRow = snap.rows.first { it.mod.manifest.id == "alpha_tools" }
            assertNotNull(alphaRow.mod.iconBytes)
            assertFalse(alphaRow.isDisabled)
            assertFalse(alphaRow.isError)
            assertEquals(1.0f, alphaRow.alpha, 1e-4f)
            assertFalse(alphaRow.isIconDesaturated)
            assertFalse(alphaRow.hasErrorBadge)

            val betaRow = snap.rows.first { it.mod.manifest.id == "beta_shaders" }
            assertNotNull(betaRow.mod.iconBytes)
            assertTrue(betaRow.isDisabled)
            assertEquals(0.5f, betaRow.alpha, 1e-4f)
            assertTrue(betaRow.isIconDesaturated)

            val gammaRow = snap.rows.first { it.mod.manifest.id == "gamma_addon" }
            assertTrue(gammaRow.isError)
            assertTrue(gammaRow.hasErrorBadge)

            // Verify right panel details + link validation on alpha_tools
            tapAt(engine, alphaRow.rowButton.rect.centerX(), alphaRow.rowButton.rect.centerY())
            snap = screen.currentSnapshot
            val alphaDetails = snap.details!!
            assertEquals("Alpha Tools", alphaDetails.titleText)
            assertEquals("Author: AliceWonder", alphaDetails.authorText)
            assertNull("Config button must be hidden when config.json is absent", alphaDetails.configButton)
            assertEquals(2, alphaDetails.linkButtons.size)

            val launchedUrls = mutableListOf<String>()
            engine.modLinkLauncher = { intent ->
                launchedUrls.add(intent.dataString.orEmpty())
                true
            }
            val safeLinkBtn = alphaDetails.linkButtons.first { it.first.startsWith("https://") }.second
            val unsafeLinkBtn = alphaDetails.linkButtons.first { it.first.startsWith("javascript:") }.second
            tapAt(engine, safeLinkBtn.rect.centerX(), safeLinkBtn.rect.centerY())
            assertEquals(listOf("https://example.com/alpha"), launchedUrls)
            tapAt(engine, unsafeLinkBtn.rect.centerX(), unsafeLinkBtn.rect.centerY())
            assertEquals("Unsafe javascript: URL must be blocked", 1, launchedUrls.size)

            // Verify error details on gamma_addon list exact missing dependency
            tapAt(engine, gammaRow.rowButton.rect.centerX(), gammaRow.rowButton.rect.centerY())
            val gammaDetails = screen.currentSnapshot.details!!
            assertTrue(gammaDetails.isError)
            assertTrue(gammaDetails.missingDependencyLines.any { it.contains("Beta Shaders") || it.contains("beta_shaders") })
            assertTrue(gammaDetails.missingDependencyLines.any { it.contains("Gamma Addon requires Beta Shaders.") })

            // Verify search filters in real-time by Name AND Author
            screen.setSearchQuery("Shader")
            assertEquals(listOf("beta_shaders"), screen.currentSnapshot.rows.map { it.mod.manifest.id })

            screen.setSearchQuery("alicewonder")
            assertEquals(listOf("alpha_tools"), screen.currentSnapshot.rows.map { it.mod.manifest.id })

            screen.setSearchQuery("")
            assertEquals(3, screen.currentSnapshot.rows.size)

            // Toggling alpha_tools triggers Restart Required banner cleanly
            val alphaSelectRow = screen.currentSnapshot.rows.first { it.mod.manifest.id == "alpha_tools" }
            tapAt(engine, alphaSelectRow.rowButton.rect.centerX(), alphaSelectRow.rowButton.rect.centerY())
            val toggleBtn = screen.currentSnapshot.details!!.toggleButton
            tapAt(engine, toggleBtn.rect.centerX(), toggleBtn.rect.centerY())
            assertTrue(engine.modRegistry.restartRequired)
            assertEquals(ModRegistry.RESTART_REQUIRED_BANNER, screen.currentSnapshot.restartBannerText)
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `ModConfigScreen renders toggles, sliders, and text fields for config json and persists edits across reload`() {
        val cfgDir = File(modsDir, "config_mod").apply { mkdirs() }
        File(cfgDir, "manifest.yml").writeText(
            """
            id: config_mod
            name: Config Showcase
            version: 1.0.0
            author: ConfigDev
            description: Mod with full config.json support.
            """.trimIndent()
        )
        File(cfgDir, "config.json").writeText(
            """
            {
              "enableFeature": {
                "type": "boolean",
                "label": "Enable Feature",
                "value": false
              },
              "reachScale": {
                "type": "float",
                "label": "Reach Scale",
                "value": 1.0,
                "min": 0.5,
                "max": 3.0,
                "step": 0.5
              },
              "maxParticles": 64,
              "greeting": "Hello World"
            }
            """.trimIndent()
        )

        // Also package a .zip mod with config.json to verify override persistence without archive extraction
        val zipConfigFile = File(modsDir, "zip_cfg.zip")
        writeZipMod(
            zipConfigFile,
            mapOf(
                "manifest.yml" to """
                    id: zip_cfg
                    name: Zip Config Mod
                    version: 1.0.0
                    author: ZipDev
                """.trimIndent().toByteArray(Charsets.UTF_8),
                "config.json" to """
                    {
                      "turbo": true,
                      "power": 10
                    }
                """.trimIndent().toByteArray(Charsets.UTF_8)
            )
        )

        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        engine.onSurfaceChanged(1920, 1080)
        try {
            engine.openModsScreen()
            val modsScreen = engine.uiRenderer.modsScreen
            val folderRow = modsScreen.currentSnapshot.rows.first { it.mod.manifest.id == "config_mod" }
            tapAt(engine, folderRow.rowButton.rect.centerX(), folderRow.rowButton.rect.centerY())

            val configBtn = modsScreen.currentSnapshot.details!!.configButton
            assertNotNull("Config button must appear when config.json exists", configBtn)
            tapAt(engine, configBtn!!.rect.centerX(), configBtn.rect.centerY())
            assertEquals(AppState.MOD_CONFIG, engine.currentAppState)

            val cfgScreen = engine.uiRenderer.modConfigScreen
            val snap = cfgScreen.currentSnapshot
            assertEquals(4, snap.rows.size)

            val boolRow = snap.rows.first { it.entry.key == "enableFeature" }
            assertEquals(ModConfigControlKind.TOGGLE, boolRow.controlKind)
            assertEquals("OFF", boolRow.toggleButton!!.label)

            val sliderRow = snap.rows.first { it.entry.key == "reachScale" }
            assertEquals(ModConfigControlKind.SLIDER, sliderRow.controlKind)
            assertNotNull(sliderRow.minusButton)
            assertNotNull(sliderRow.plusButton)

            val intTextRow = snap.rows.first { it.entry.key == "maxParticles" }
            assertEquals(ModConfigControlKind.TEXT_FIELD, intTextRow.controlKind)

            val strTextRow = snap.rows.first { it.entry.key == "greeting" }
            assertEquals(ModConfigControlKind.TEXT_FIELD, strTextRow.controlKind)

            // Toggle boolean ON
            tapAt(engine, boolRow.toggleButton!!.rect.centerX(), boolRow.toggleButton!!.rect.centerY())
            assertEquals(true, cfgScreen.getEntry("enableFeature")!!.value)

            // Tap '+' on bounded float slider (1.0 + 0.5 = 1.5)
            tapAt(engine, sliderRow.plusButton!!.rect.centerX(), sliderRow.plusButton!!.rect.centerY())
            assertEquals(1.5, (cfgScreen.getEntry("reachScale")!!.value as Number).toDouble(), 1e-4)

            // Focus and edit unclamped Int and String text fields
            tapAt(engine, intTextRow.inputButton!!.rect.centerX(), intTextRow.inputButton!!.rect.centerY())
            assertEquals("maxParticles", cfgScreen.activeInputKey)
            cfgScreen.setTextFieldValue("maxParticles", "128")
            assertEquals(128, cfgScreen.getEntry("maxParticles")!!.value)

            tapAt(engine, strTextRow.inputButton!!.rect.centerX(), strTextRow.inputButton!!.rect.centerY())
            assertEquals("greeting", cfgScreen.activeInputKey)
            cfgScreen.setTextFieldValue("greeting", "Tessellate Rocks")
            assertEquals("Tessellate Rocks", cfgScreen.getEntry("greeting")!!.value)

            // Save & return to Mods screen
            val saveBtn = cfgScreen.currentSnapshot.saveButton
            tapAt(engine, saveBtn.rect.centerX(), saveBtn.rect.centerY())
            val backBtn = cfgScreen.currentSnapshot.backButton
            tapAt(engine, backBtn.rect.centerX(), backBtn.rect.centerY())
            assertEquals(AppState.MODS, engine.currentAppState)

            // Verify persisted directly to folder config.json
            val savedFolderJson = JSONObject(File(cfgDir, "config.json").readText(Charsets.UTF_8))
            assertEquals(true, savedFolderJson.getJSONObject("enableFeature").getBoolean("value"))
            assertEquals(1.5, savedFolderJson.getJSONObject("reachScale").getDouble("value"), 1e-4)
            assertEquals(128, savedFolderJson.getInt("maxParticles"))
            assertEquals("Tessellate Rocks", savedFolderJson.getString("greeting"))

            // Edit zip mod config -> persisted to mods_config/zip_cfg.json without extracting zip
            val zipRow = modsScreen.currentSnapshot.rows.first { it.mod.manifest.id == "zip_cfg" }
            tapAt(engine, zipRow.rowButton.rect.centerX(), zipRow.rowButton.rect.centerY())
            tapAt(
                engine,
                modsScreen.currentSnapshot.details!!.configButton!!.rect.centerX(),
                modsScreen.currentSnapshot.details!!.configButton!!.rect.centerY()
            )
            assertEquals(AppState.MOD_CONFIG, engine.currentAppState)
            val turboRow = cfgScreen.currentSnapshot.rows.first { it.entry.key == "turbo" }
            tapAt(engine, turboRow.toggleButton!!.rect.centerX(), turboRow.toggleButton!!.rect.centerY())
            cfgScreen.setTextFieldValue("power", "99")
            cfgScreen.saveCurrentConfig()

            val overrideFile = ModConfigStore.resolveArchiveOverrideFile(context, "zip_cfg")
            assertTrue(overrideFile.exists())
            assertFalse("Zip archive must never be extracted into mods/", File(modsDir, "zip_cfg").exists())
        } finally {
            engine.worldScene.destroySession()
        }

        // Verify persisted values reload cleanly on fresh engine boot
        val restarted = TessellateEngine(context)
        awaitJob(restarted.initialSettingsLoadJob)
        try {
            val reloadedFolderEntries = ModConfigStore.loadMergedConfig(context, restarted.modRegistry.getMod("config_mod")!!)
            assertEquals(true, reloadedFolderEntries.first { it.key == "enableFeature" }.value)
            assertEquals(1.5, (reloadedFolderEntries.first { it.key == "reachScale" }.value as Number).toDouble(), 1e-4)
            assertEquals(128, reloadedFolderEntries.first { it.key == "maxParticles" }.value)
            assertEquals("Tessellate Rocks", reloadedFolderEntries.first { it.key == "greeting" }.value)

            val reloadedZipEntries = ModConfigStore.loadMergedConfig(context, restarted.modRegistry.getMod("zip_cfg")!!)
            assertEquals(false, reloadedZipEntries.first { it.key == "turbo" }.value)
            assertEquals(99, reloadedZipEntries.first { it.key == "power" }.value)
        } finally {
            restarted.worldScene.destroySession()
        }
    }

    @Test
    fun `MainActivity bridges search and mod config EditTexts and handles Back navigation cleanly`() {
        val cfgDir = File(modsDir, "ui_bridge_mod").apply { mkdirs() }
        File(cfgDir, "manifest.yml").writeText(
            """
            id: ui_bridge_mod
            name: Bridge Mod
            version: 1.0.0
            author: BridgeAuthor
            """.trimIndent()
        )
        File(cfgDir, "config.json").writeText("""{"note": "initial"}""")

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val engine = activity.surfaceView!!.engine
        awaitJob(engine.initialSettingsLoadJob)
        engine.onSurfaceChanged(1920, 1080)

        try {
            engine.openModsScreen()
            ShadowLooper.idleMainLooper()
            assertEquals(View.VISIBLE, activity.modsSearchEditText.visibility)
            assertEquals(View.GONE, activity.modConfigEditText.visibility)

            activity.modsSearchEditText.setText("Bridge")
            ShadowLooper.idleMainLooper()
            assertEquals("Bridge", engine.uiRenderer.modsScreen.searchQuery)
            assertEquals(1, engine.uiRenderer.modsScreen.currentSnapshot.rows.size)

            val mod = engine.modRegistry.getMod("ui_bridge_mod")!!
            engine.openModConfigScreen(mod)
            ShadowLooper.idleMainLooper()
            assertEquals(AppState.MOD_CONFIG, engine.currentAppState)
            assertEquals(View.GONE, activity.modsSearchEditText.visibility)

            val noteBtn = engine.uiRenderer.modConfigScreen.currentSnapshot.rows.first().inputButton!!
            tapAt(engine, noteBtn.rect.centerX(), noteBtn.rect.centerY())
            ShadowLooper.idleMainLooper()
            assertEquals(View.VISIBLE, activity.modConfigEditText.visibility)
            activity.modConfigEditText.setText("updated note")
            ShadowLooper.idleMainLooper()
            assertEquals("updated note", engine.uiRenderer.modConfigScreen.getEntry("note")!!.value)

            // Back from MOD_CONFIG -> MODS -> MENU
            activity.onBackPressedDispatcher.onBackPressed()
            ShadowLooper.idleMainLooper()
            assertEquals(AppState.MODS, engine.currentAppState)

            activity.onBackPressedDispatcher.onBackPressed()
            ShadowLooper.idleMainLooper()
            assertEquals(AppState.MENU, engine.currentAppState)
            assertEquals(View.GONE, activity.modsSearchEditText.visibility)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
