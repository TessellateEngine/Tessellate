// Total tests in this file: 12
package com.nitrous.tessellate

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.logging.TessellateLogcatReader
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModConfigStore
import com.nitrous.tessellate.modding.ModConsentStore
import com.nitrous.tessellate.modding.ModPackageFormat
import com.nitrous.tessellate.modding.ModRegistry
import com.nitrous.tessellate.modding.ModScanner
import com.nitrous.tessellate.modding.ModStatus
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingControlType
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.settings.VanillaSettingsRegistrar
import com.nitrous.tessellate.ui.ModConfigControlKind
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Job
import com.nitrous.tessellate.karmi.dom.KarmiJsonObject as JSONObject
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

// --- Merged from Tdd028aModLoaderBackendTest.kt (5 tests) ---
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd028aModLoaderBackendTest {

    private lateinit var context: Context
    private lateinit var baseFilesDir: File
    private lateinit var modsDir: File
    private lateinit var modsStateFile: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        baseFilesDir = WorldSaveManager.getBaseFilesDir(context)
        modsDir = File(baseFilesDir, ModScanner.MODS_DIR_NAME)
        modsStateFile = File(baseFilesDir, ModRegistry.MODS_STATE_FILE_NAME)
        cleanModSandbox()
    }

    @After
    fun tearDown() {
        cleanModSandbox()
    }

    private fun cleanModSandbox() {
        modsDir.deleteRecursively()
        modsStateFile.delete()
        File(baseFilesDir, "${ModRegistry.MODS_STATE_FILE_NAME}.tmp").delete()
        File(baseFilesDir, ModConsentStore.CONSENTS_FILE_NAME).delete()
        File(baseFilesDir, "settings.json").delete()
    }

    private fun awaitJob(job: Job, timeoutMs: Long = 5000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!job.isCompleted && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(5)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Expected coroutine Job to finish within ${timeoutMs}ms", job.isCompleted)
    }

    private fun writeZipMod(archiveFile: File, entries: Map<String, String>) {
        archiveFile.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(archiveFile)).use { zos ->
            for ((path, content) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
    }

    @Test
    fun `folder initialization creates mods directory and nomedia on engine startup`() {
        assertFalse(modsDir.exists())

        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            assertTrue("mods/ directory must be created on startup", modsDir.exists() && modsDir.isDirectory)
            val noMedia = File(modsDir, ModScanner.NOMEDIA_FILE_NAME)
            assertTrue(".nomedia file must exist inside mods/", noMedia.exists() && noMedia.isFile)
            assertTrue(engine.modRegistry.mods.isEmpty())
            assertFalse(engine.modRegistry.restartRequired)
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `scans folder zip and tmod directly from stream without extracting and parses full manifest`() {
        // 1. Unzipped folder mod
        val folderModDir = File(modsDir, "folder_mod").apply { mkdirs() }
        File(folderModDir, "manifest.yml").writeText(
            """
            id: folder_mod
            name: Folder Tweaks
            version: 1.2.0
            author: Alice
            description: Adds folder tweaks to settings.
            links:
              homepage: https://example.com/folder_mod
              source: https://git.example.com/alice/folder_mod
            dependencies: []
            """.trimIndent()
        )
        File(folderModDir, "init.lua").writeText(
            """
            FolderLoaded = true
            """.trimIndent()
        )

        // 2. .zip archive mod (at archive root)
        val zipModFile = File(modsDir, "zip_pack.zip")
        writeZipMod(
            zipModFile,
            mapOf(
                "manifest.yml" to """
                    id: zip_mod
                    name: Zip Utilities
                    version: 2.0.1
                    author: Bob
                    description: >
                      Streams straight from
                      the zip archive.
                    links:
                      issues: https://example.com/zip_mod/issues
                """.trimIndent(),
                "Permissions.json" to """
                    {
                      "allow_os_quit": false,
                      "allow_file_io": true
                    }
                """.trimIndent(),
                "init.lua" to """
                    ZipLoaded = true
                """.trimIndent()
            )
        )

        // 3. .tmod archive mod (nested inside a single top-level directory)
        val tmodFile = File(modsDir, "awesome.tmod")
        writeZipMod(
            tmodFile,
            mapOf(
                "awesome_root/manifest.yml" to """
                    id: tmod_mod
                    name: Tmod Pack
                    version: 0.9.5
                    author: Charlie
                    description: Custom .tmod bundle
                    dependencies:
                      - zip_mod
                """.trimIndent(),
                "awesome_root/Permissions.json" to """
                    {
                      "allow_os_quit": true,
                      "allow_file_io": false
                    }
                """.trimIndent(),
                "awesome_root/init.lua" to """
                    TmodLoaded = true
                """.trimIndent()
            )
        )

        val snapshotBeforeScan = modsDir.listFiles()?.map { it.name }?.sorted().orEmpty()

        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            val allMods = engine.modRegistry.mods
            assertEquals(3, allMods.size)

            val folderLoaded = engine.modRegistry.getMod("folder_mod")!!
            assertEquals(ModPackageFormat.FOLDER, folderLoaded.format)
            assertEquals(ModStatus.LOADED, folderLoaded.status)
            assertEquals("Folder Tweaks", folderLoaded.manifest.name)
            assertEquals("1.2.0", folderLoaded.manifest.version)
            assertEquals("Alice", folderLoaded.manifest.author)
            assertEquals("Adds folder tweaks to settings.", folderLoaded.manifest.description)
            assertEquals("https://example.com/folder_mod", folderLoaded.manifest.links["homepage"])
            assertEquals("https://git.example.com/alice/folder_mod", folderLoaded.manifest.links["source"])
            assertFalse(folderLoaded.hasPermissionsJson)
            assertTrue(engine.luaModRuntime.evalInMod("folder_mod", "return FolderLoaded").toboolean())

            val zipLoaded = engine.modRegistry.getMod("zip_mod")!!
            assertEquals(ModPackageFormat.ZIP, zipLoaded.format)
            assertEquals(ModStatus.LOADED, zipLoaded.status)
            assertEquals("Zip Utilities", zipLoaded.manifest.name)
            assertEquals("2.0.1", zipLoaded.manifest.version)
            assertEquals("Bob", zipLoaded.manifest.author)
            assertEquals("Streams straight from the zip archive.", zipLoaded.manifest.description)
            assertEquals("https://example.com/zip_mod/issues", zipLoaded.manifest.links["issues"])
            assertTrue(zipLoaded.hasPermissionsJson)
            assertFalse(zipLoaded.manifest.permissions.allowOsQuit)
            assertTrue(zipLoaded.manifest.permissions.allowFileIo)
            assertTrue(engine.luaModRuntime.evalInMod("zip_mod", "return ZipLoaded").toboolean())

            val tmodLoaded = engine.modRegistry.getMod("tmod_mod")!!
            assertEquals(ModPackageFormat.TMOD, tmodLoaded.format)
            assertEquals(ModStatus.LOADED, tmodLoaded.status)
            assertEquals(listOf("zip_mod"), tmodLoaded.manifest.dependencies)
            assertTrue(tmodLoaded.hasPermissionsJson)
            assertTrue(tmodLoaded.manifest.permissions.allowOsQuit)
            assertFalse(tmodLoaded.manifest.permissions.allowFileIo)
            assertTrue(engine.luaModRuntime.evalInMod("tmod_mod", "return TmodLoaded").toboolean())

        // 3. Verify topological sort loads dependencies before dependents even when names sort inversely
        val discovered = ModScanner.scanModsDirectory(modsDir)
        val orderRes = com.nitrous.tessellate.modding.ModDependencyResolver.resolve(
            discovered,
            mapOf("zip_mod" to true, "tmod_mod" to true, "folder_mod" to true)
        )
        val zipIdx = orderRes.loadOrderIds.indexOf("zip_mod")
        val tmodIdx = orderRes.loadOrderIds.indexOf("tmod_mod")
        assertTrue("Dependency zip_mod must load before dependent tmod_mod", zipIdx in 0 until tmodIdx)

        // Verify NHPHP constraint: .zip and .tmod were NOT extracted onto disk in mods/ or cache
            val snapshotAfterScan = modsDir.listFiles()?.map { it.name }?.sorted().orEmpty()
            assertEquals(
                listOf(".nomedia", "awesome.tmod", "folder_mod", "zip_pack.zip"),
                snapshotAfterScan
            )
            assertFalse("Snapshot before should not contain extracted dirs", snapshotBeforeScan.contains("awesome_root"))
            assertFalse("No extracted directory for zip_mod", File(modsDir, "zip_pack").exists())
            assertFalse("No extracted directory for awesome.tmod", File(modsDir, "awesome").exists())
            assertFalse("No extracted awesome_root directory", File(modsDir, "awesome_root").exists())
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `rejects zip slip traversal paths inside archive mods`() {
        val maliciousTmod = File(modsDir, "malicious.tmod")
        writeZipMod(
            maliciousTmod,
            mapOf(
                "manifest.yml" to """
                    id: evil_mod
                    name: Evil Mod
                    version: 1.0.0
                """.trimIndent(),
                "../../escape.lua" to "EvilRan = true"
            )
        )

        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            val loaded = engine.modRegistry.mods.single()
            assertEquals(ModStatus.ERROR_INVALID_MANIFEST, loaded.status)
            assertFalse(loaded.isLoadedInSession)
            assertTrue(loaded.errorMessage.orEmpty().contains("unsafe", ignoreCase = true))
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `dependency resolver marks missing or disabled dependencies as ERROR_MISSING_DEPENDENCY and sorts topological load order`() {
        // Mod A requires Mod B (currently missing)
        val modADir = File(modsDir, "mod_a").apply { mkdirs() }
        File(modADir, "manifest.yml").writeText(
            """
            id: mod_a
            name: Mod A
            version: 1.0.0
            author: Dev
            dependencies:
              - mod_b
            """.trimIndent()
        )
        File(modADir, "Permissions.json").writeText(
            """{"capabilities": ["settings.register.own"]}"""
        )
        ModConsentStore(File(baseFilesDir, ModConsentStore.CONSENTS_FILE_NAME)).apply {
            recordConsent("mod_a", setOf(ModCapabilities.SETTINGS_REGISTER_OWN))
        }
        File(modADir, "init.lua").writeText(
            """
            local res = settings.registerSection('{"id":"general","name":"Mod A","settings":[{"id":"ready","type":"toggle","label":"Mod A Ready","default":true}]}')
            assert(res.ok, res.detail or "mod_a registerSection failed")
            """.trimIndent()
        )

        // Cyclic pair C <-> D
        writeZipMod(
            File(modsDir, "mod_c.zip"),
            mapOf(
                "manifest.yml" to """
                    id: mod_c
                    name: Mod C
                    version: 1.0.0
                    dependencies: [mod_d]
                """.trimIndent()
            )
        )
        writeZipMod(
            File(modsDir, "mod_d.zip"),
            mapOf(
                "manifest.yml" to """
                    id: mod_d
                    name: Mod D
                    version: 1.0.0
                    dependencies: [mod_c]
                """.trimIndent()
            )
        )

        // Boot 1: Mod B missing -> Mod A must fail with ERROR_MISSING_DEPENDENCY ("Mod A requires mod_b.")
        val bootMissing = TessellateEngine(context)
        awaitJob(bootMissing.initialSettingsLoadJob)
        try {
            val modA = bootMissing.modRegistry.getMod("mod_a")!!
            assertEquals(ModStatus.ERROR_MISSING_DEPENDENCY, modA.status)
            assertFalse(modA.isLoadedInSession)
            assertEquals(listOf("mod_b"), modA.missingDependencies)
            assertEquals("Mod A requires mod_b (not present).", modA.errorMessage)
            assertNull("Mod A must not run Lua if dependency is missing", bootMissing.settingsRegistry.getSetting("mod_a:ready"))

            assertEquals(ModStatus.ERROR_CYCLIC_DEPENDENCY, bootMissing.modRegistry.getMod("mod_c")!!.status)
            assertEquals(ModStatus.ERROR_CYCLIC_DEPENDENCY, bootMissing.modRegistry.getMod("mod_d")!!.status)
        } finally {
            bootMissing.worldScene.destroySession()
        }

        // Remove cyclic mods, add Mod B as .tmod, and verify dependency load order (B before A)
        File(modsDir, "mod_c.zip").delete()
        File(modsDir, "mod_d.zip").delete()
        writeZipMod(
            File(modsDir, "mod_b.tmod"),
            mapOf(
                "manifest.yml" to """
                    id: mod_b
                    name: Mod B
                    version: 1.0.0
                    author: CoreTeam
                """.trimIndent(),
                "Permissions.json" to """{"capabilities": ["settings.register.own"]}""",
                "init.lua" to """
                    local res = settings.registerSection('{"id":"core_sec","name":"Mod B","settings":[{"id":"core","type":"toggle","label":"Mod B Core","default":true}]}')
                    assert(res.ok, res.detail or "mod_b registerSection failed")
                """.trimIndent()
            )
        )

        ModConsentStore(File(baseFilesDir, ModConsentStore.CONSENTS_FILE_NAME)).apply {
            recordConsent("mod_b", setOf(ModCapabilities.SETTINGS_REGISTER_OWN))
        }

        val bootBothEnabled = TessellateEngine(context)
        awaitJob(bootBothEnabled.initialSettingsLoadJob)
        try {
            val modB = bootBothEnabled.modRegistry.getMod("mod_b")!!
            val modA = bootBothEnabled.modRegistry.getMod("mod_a")!!
            assertEquals(ModStatus.LOADED, modB.status)
            assertEquals(ModStatus.LOADED, modA.status)
            assertTrue(modB.isLoadedInSession)
            assertTrue(modA.isLoadedInSession)
            assertNotNull(bootBothEnabled.settingsRegistry.getSetting("mod_b:core"))
            assertNotNull(bootBothEnabled.settingsRegistry.getSetting("mod_a:ready"))

            // Disable Mod B -> triggers Restart Required, persists mods_state.json, NO hot reload
            assertTrue(bootBothEnabled.modRegistry.toggleMod("mod_b", false))
            assertTrue(bootBothEnabled.modRegistry.restartRequired)
            assertEquals(ModStatus.LOADED, bootBothEnabled.modRegistry.getMod("mod_b")!!.status)
            assertEquals(ModStatus.LOADED, bootBothEnabled.modRegistry.getMod("mod_a")!!.status)
        } finally {
            bootBothEnabled.worldScene.destroySession()
        }

        // Boot 3 (Restart with Mod B disabled in mods_state.json): Mod A must say "Mod A requires Mod B (not present)."
        val bootDisabledDep = TessellateEngine(context)
        awaitJob(bootDisabledDep.initialSettingsLoadJob)
        try {
            val modB = bootDisabledDep.modRegistry.getMod("mod_b")!!
            val modA = bootDisabledDep.modRegistry.getMod("mod_a")!!
            assertEquals(ModStatus.DISABLED, modB.status)
            assertFalse(modB.isEnabled)
            assertFalse(modB.isLoadedInSession)
            assertNull(bootDisabledDep.settingsRegistry.getSetting("mod_b:core"))

            assertEquals(ModStatus.ERROR_MISSING_DEPENDENCY, modA.status)
            assertEquals(listOf("mod_b"), modA.missingDependencies)
            assertEquals("Mod A requires Mod B (not present).", modA.errorMessage)
            assertNull(bootDisabledDep.settingsRegistry.getSetting("mod_a:ready"))
        } finally {
            bootDisabledDep.worldScene.destroySession()
        }
    }

    @Test
    fun `toggleMod persists to mods_state json without hot reloading and triggers Restart Required banner`() {
        val modDir = File(modsDir, "sample_mod").apply { mkdirs() }
        File(modDir, "manifest.yml").writeText(
            """
            id: sample_mod
            name: Sample Mod
            version: 1.0.0
            author: Tester
            """.trimIndent()
        )
        File(modDir, "Permissions.json").writeText(
            """{"capabilities": ["settings.register.own"]}"""
        )
        ModConsentStore(File(baseFilesDir, ModConsentStore.CONSENTS_FILE_NAME)).apply {
            recordConsent("sample_mod", setOf(ModCapabilities.SETTINGS_REGISTER_OWN))
        }
        File(modDir, "init.lua").writeText(
            """
            SampleFlag = "active_this_session"
            local res = settings.registerSection('{"id":"main","name":"Sample","settings":[{"id":"flag","type":"toggle","label":"Sample Flag","default":true}]}')
            assert(res.ok, res.detail or "sample_mod registerSection failed")
            """.trimIndent()
        )

        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        engine.onSurfaceChanged(1920, 1080)
        try {
            engine.openSettingsFrom(AppState.MENU)
            val screen = engine.uiRenderer.settingsScreen
            assertNull(screen.currentRestartBannerText)
            assertFalse(engine.modRegistry.restartRequired)
            assertTrue(engine.modRegistry.getMod("sample_mod")!!.isEnabled)
            assertEquals(ModStatus.LOADED, engine.modRegistry.getMod("sample_mod")!!.status)

            // Disable mod -> persists to mods_state.json, does NOT hot-unload, raises Restart Required banner
            assertTrue(engine.toggleMod("sample_mod", false))
            assertTrue(modsStateFile.exists())
            val persisted = engine.modRegistry.readModsState(modsStateFile)
            assertEquals(false, persisted["sample_mod"])

            // Active session remains untouched (no hot-reload/unload)
            val afterToggle = engine.modRegistry.getMod("sample_mod")!!
            assertFalse(afterToggle.isEnabled)
            assertEquals(ModStatus.LOADED, afterToggle.status)
            assertTrue(afterToggle.isLoadedInSession)
            assertNotNull(engine.settingsRegistry.getSetting("sample_mod:flag"))
            assertEquals("active_this_session", engine.luaModRuntime.evalInMod("sample_mod", "return SampleFlag").tojstring())

            // Banner state
            assertTrue(engine.modRegistry.restartRequired)
            assertEquals(ModRegistry.RESTART_REQUIRED_BANNER, engine.modRegistry.restartBannerMessage)
            assertEquals(ModRegistry.RESTART_REQUIRED_BANNER, screen.currentRestartBannerText)
            assertEquals(ModRegistry.RESTART_REQUIRED_BANNER, screen.currentStatusBannerText)

            // Toggling back to original boot state clears Restart Required banner
            assertTrue(engine.toggleMod("sample_mod", true))
            assertFalse(engine.modRegistry.restartRequired)
            assertNull(engine.modRegistry.restartBannerMessage)
            assertNull(screen.currentRestartBannerText)

            // Toggle off again before simulated restart
            assertTrue(engine.toggleMod("sample_mod", false))
            assertTrue(engine.modRegistry.restartRequired)
        } finally {
            engine.worldScene.destroySession()
        }

        // Simulated restart -> sample_mod stays disabled, is not loaded in Lua, and Restart Required banner is cleared
        val restarted = TessellateEngine(context)
        awaitJob(restarted.initialSettingsLoadJob)
        try {
            val reloaded = restarted.modRegistry.getMod("sample_mod")!!
            assertFalse(reloaded.isEnabled)
            assertEquals(ModStatus.DISABLED, reloaded.status)
            assertFalse(reloaded.isLoadedInSession)
            assertNull(restarted.settingsRegistry.getSetting("sample_mod:flag"))
            assertFalse(restarted.modRegistry.restartRequired)
            assertNull(restarted.modRegistry.restartBannerMessage)
        } finally {
            restarted.worldScene.destroySession()
        }
    }
}

// --- Merged from Tdd028bModMenuUiTest.kt (4 tests) ---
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
            assertTrue(gammaDetails.missingDependencyLines.any { it.contains("Gamma Addon requires Beta Shaders (not present).") })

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

// --- Merged from Tdd028cLoggingAndSharingTest.kt (3 tests) ---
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

            assertTrue(engine.settingsRegistry.setValue("tessellate:misc_show_debug_tab", true).isValid)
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
