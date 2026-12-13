package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.modding.ModPackageFormat
import com.nitrous.tessellate.modding.ModRegistry
import com.nitrous.tessellate.modding.ModScanner
import com.nitrous.tessellate.modding.ModStatus
import com.nitrous.tessellate.save.WorldSaveManager
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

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
        File(modADir, "init.lua").writeText(
            """
            Settings.register("mod_a:ready", {
                type = "toggle",
                label = "Mod A Ready",
                default = true,
                get = function() return true end,
                set = function(v) end
            })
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
            assertEquals("Mod A requires mod_b.", modA.errorMessage)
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
                "init.lua" to """
                    Settings.register("mod_b:core", {
                        type = "toggle",
                        label = "Mod B Core",
                        default = true,
                        get = function() return true end,
                        set = function(v) end
                    })
                """.trimIndent()
            )
        )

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

        // Boot 3 (Restart with Mod B disabled in mods_state.json): Mod A must say "Mod A requires Mod B."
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
            assertEquals("Mod A requires Mod B.", modA.errorMessage)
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
        File(modDir, "init.lua").writeText(
            """
            SampleFlag = "active_this_session"
            Settings.register("sample_mod:flag", {
                type = "toggle",
                label = "Sample Flag",
                default = true,
                get = function() return true end,
                set = function(v) end
            })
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
