package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.modding.ModPackageFormat
import com.nitrous.tessellate.modding.ModScanner
import com.nitrous.tessellate.save.WorldSaveData
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.storage.AndroidWorldStorage
import com.nitrous.tessellate.storage.WorldStorage
import com.nitrous.tessellate.ui.UiLayoutLoader
import com.nitrous.tessellate.ui.model.UiLayoutParser
import com.nitrous.tessellate.world.GameMode
import com.nitrous.tessellate.world.WorldType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Verification test suite for TDD-029 Phase 2: Storage Abstraction, UI Layout Split, & ModManifest Split.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd029Phase2StorageAndUiSplitTest {

    private lateinit var context: Context
    private val cleanupFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, UiLayoutLoader.LAYOUT_FILE_NAME).delete()
    }

    @After
    fun tearDown() {
        File(context.filesDir, UiLayoutLoader.LAYOUT_FILE_NAME).delete()
        cleanupFiles.forEach { it.deleteRecursively() }
        cleanupFiles.clear()
    }

    @Test
    fun androidWorldStorage_resolvesUnderFilesDirAndWorksWithWorldSaveManager() {
        val storage: WorldStorage = AndroidWorldStorage(context)
        val savesRoot = File(context.filesDir, WorldSaveManager.SAVES_DIR_NAME)

        val worldDir = storage.resolveWorldDirectory("Phase2_Test_World")
        cleanupFiles.add(worldDir)

        assertEquals(File(savesRoot, "Phase2_Test_World").canonicalPath, worldDir.canonicalPath)

        // Traversal attempt is sanitized inside context.filesDir/saves
        val traversalDir = storage.resolveWorldDirectory("../../escape:world")
        cleanupFiles.add(traversalDir)
        assertTrue(traversalDir.canonicalPath.startsWith(savesRoot.canonicalPath + File.separator))

        // WorldSaveManager accepts the resolved File directly and persists level.json
        val saveManager = WorldSaveManager(worldDir)
        val saveData = WorldSaveData(
            worldName = "Phase2 Test World",
            seed = 42L,
            gamemode = GameMode.CREATIVE,
            worldType = WorldType.FLAT,
            playerX = 0.0,
            playerY = 70.0,
            playerZ = 0.0,
            playerYaw = 0f,
            playerPitch = 0f,
            folderName = worldDir.name
        )
        assertTrue(saveManager.saveLevelDataSync(saveData))
        assertTrue(File(worldDir, WorldSaveManager.LEVEL_FILE_NAME).isFile)

        val reloaded = WorldSaveManager.parseLevelData(File(worldDir, WorldSaveManager.LEVEL_FILE_NAME))
        assertNotNull(reloaded)
        assertEquals("Phase2 Test World", reloaded!!.worldName)
        assertEquals(42L, reloaded.seed)
    }

    @Test
    fun uiLayoutLoader_delegatesToCoreUiLayoutParserForAssetsAndOverrides() {
        val assetLayout = UiLayoutLoader.load(context)
        assertEquals(176f, assetLayout.inventory.panelWidth, 1e-4f)

        val overrideJson = """
            {
              "inventory": {
                "panelWidth": 222.0,
                "panelHeight": 199.0
              }
            }
        """.trimIndent()
        val overrideFile = File(context.filesDir, UiLayoutLoader.LAYOUT_FILE_NAME)
        overrideFile.writeText(overrideJson)

        val loadedOverride = UiLayoutLoader.load(context)
        val directParsed = UiLayoutParser.parseJson(overrideJson)
        assertNotNull(directParsed)
        assertEquals(directParsed!!.inventory.panelWidth, loadedOverride.inventory.panelWidth, 1e-4f)
        assertEquals(222f, loadedOverride.inventory.panelWidth, 1e-4f)
        assertEquals(199f, loadedOverride.inventory.panelHeight, 1e-4f)
    }

    @Test
    fun modScanner_parsesArchiveManifestIntoCoreModManifest() {
        val zipFile = File(context.cacheDir, "tdd029_phase2_sample.tmod")
        cleanupFiles.add(zipFile)

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.yml"))
            zos.write(
                """
                    id: core_split_mod
                    name: Core Split Mod
                    version: 1.2.3
                    author: Tessellate
                    description: Verifies ModManifest lives in :core
                    dependencies:
                      - base_api
                """.trimIndent().toByteArray(Charsets.UTF_8)
            )
            zos.closeEntry()
        }
        zipFile.writeBytes(baos.toByteArray())

        val pkg = ModScanner.scanArchiveMod(zipFile, ModPackageFormat.TMOD)
        assertNotNull(pkg.manifest)
        val manifest = pkg.manifest!!
        assertEquals("core_split_mod", manifest.id)
        assertEquals("Core Split Mod", manifest.name)
        assertEquals("1.2.3", manifest.version)
        assertEquals(listOf("base_api"), manifest.dependencies)
    }
}
