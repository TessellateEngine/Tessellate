// Total tests in this file: 10
package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.logging.TessellateLogcatReader
import com.nitrous.tessellate.modding.ConsentTier
import com.nitrous.tessellate.modding.ModAlertManager
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModConsentStore
import com.nitrous.tessellate.modding.ModFsOperation
import com.nitrous.tessellate.modding.ModLoggingManager
import com.nitrous.tessellate.modding.ModManifestPermissions
import com.nitrous.tessellate.modding.ModRegistry
import com.nitrous.tessellate.modding.ModScanner
import com.nitrous.tessellate.modding.PermissionsJsonParser
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.world.GameMode
import com.nitrous.tessellate.world.WorldSession
import com.nitrous.tessellate.world.WorldType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.luaj.vm2.LuaTable
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0325ModdingRuntimeExpansionTest {

    private lateinit var context: Context
    private lateinit var baseFilesDir: File
    private lateinit var modsDir: File
    private lateinit var savesDir: File
    private lateinit var engine: TessellateEngine

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        baseFilesDir = WorldSaveManager.getBaseFilesDir(context)
        modsDir = File(baseFilesDir, ModScanner.MODS_DIR_NAME)
        savesDir = File(baseFilesDir, "saves")
        cleanAll()
        engine = TessellateEngine(context)
    }

    @After
    fun tearDown() {
        cleanAll()
    }

    private fun cleanAll() {
        modsDir.deleteRecursively()
        savesDir.deleteRecursively()
        File(baseFilesDir, "logs").deleteRecursively()
        File(baseFilesDir, ModRegistry.MODS_STATE_FILE_NAME).delete()
        File(baseFilesDir, ModConsentStore.CONSENTS_FILE_NAME).delete()
        File(baseFilesDir, "content").deleteRecursively()
        File(baseFilesDir, "settings.json").delete()
    }

    private fun openTestWorld(worldId: String): WorldSession {
        val session = WorldSession(
            name = worldId,
            gamemode = GameMode.CREATIVE,
            worldType = WorldType.FLAT,
            seed = 42L
        )
        val worldDir = File(savesDir, worldId)
        worldDir.mkdirs()
        engine.worldScene.startSession(session, saveStorage = WorldSaveManager(worldDir))
        return session
    }

    // =========================================================================
    // 9.1 World-Scoped Scratchpad Tests
    // =========================================================================

    @Test
    fun testWorldScratchpad_isolationAcrossWorldsAndMods_andPersistenceReload() {
        val rt = engine.luaModRuntime
        val perms = ModManifestPermissions(capabilities = emptySet())
        rt.loadMod("mod_a", "local x = 1", manifestPermissions = perms)
        rt.loadMod("mod_b", "local y = 1", manifestPermissions = perms)

        // Global scratchpad remains independent & compatible
        rt.evalInMod("mod_a", "local g = tessellate.getScratchpad(); g.globalKey = 'still_works'; tessellate.saveScratchpad()")

        // 1. Open world_one and write data for mod_a and mod_b
        openTestWorld("world_one")
        rt.evalInMod("mod_a", """
            local w = tessellate.getWorldScratchpad()
            w.phase = 7
            w.flag = true
            tessellate.saveWorldScratchpad()
        """.trimIndent())
        rt.evalInMod("mod_b", """
            local w = tessellate.getWorldScratchpad()
            w.phase = 99
            tessellate.saveWorldScratchpad()
        """.trimIndent())

        val expectedPathA = File(File(File(File(savesDir, "world_one"), "mods"), "mod_a"), "scratchpad.json")
        val expectedPathB = File(File(File(File(savesDir, "world_one"), "mods"), "mod_b"), "scratchpad.json")
        assertTrue("Expected world_one mod_a scratchpad at exact relative path", expectedPathA.isFile)
        assertTrue("Expected world_one mod_b scratchpad at exact relative path", expectedPathB.isFile)

        // 2. Switch to world_two: mod_a must see a fresh empty table, isolated from world_one
        openTestWorld("world_two")
        val phaseInWorldTwo = rt.evalInMod("mod_a", "return tessellate.getWorldScratchpad().phase")
        assertTrue("World two must not leak world one scratchpad", phaseInWorldTwo.isnil())
        rt.evalInMod("mod_a", "local w = tessellate.getWorldScratchpad(); w.phase = 200; tessellate.saveWorldScratchpad()")

        // 3. Reopen world_one cleanly via new session: both mod_a and mod_b reload persisted values
        engine.worldScene.destroySession()
        assertTrue("Global scratchpad stays compatible across world closes",
            rt.evalInMod("mod_a", "return tessellate.getScratchpad().globalKey").tojstring() == "still_works")

        openTestWorld("world_one")
        assertEquals(7, rt.evalInMod("mod_a", "return tessellate.getWorldScratchpad().phase").toint())
        assertTrue(rt.evalInMod("mod_a", "return tessellate.getWorldScratchpad().flag").toboolean())
        assertEquals(99, rt.evalInMod("mod_b", "return tessellate.getWorldScratchpad().phase").toint())
    }

    @Test
    fun testWorldScratchpad_corruptJsonRecovery_andLimits() {
        val rt = engine.luaModRuntime
        rt.loadMod("mod_limits", "local a = 1")

        // Pre-seed corrupt JSON for world_corrupt
        val corruptFile = rt.getWorldScratchpadFile("world_corrupt", "mod_limits")
        corruptFile.parentFile?.mkdirs()
        corruptFile.writeText("{ broken json !!!", Charsets.UTF_8)

        // Opening world must NOT throw or block
        openTestWorld("world_corrupt")
        val loadedVal = rt.evalInMod("mod_limits", "local t = tessellate.getWorldScratchpad(); return type(t)")
        assertEquals("table", loadedVal.tojstring())

        // 1. Cyclic reference rejected cleanly
        val cycleRes = rt.evalInMod("mod_limits", """
            local w = tessellate.getWorldScratchpad()
            local c = {}
            c.self = c
            w.cyc = c
            local ok, err = pcall(function() tessellate.saveWorldScratchpad() end)
            w.cyc = nil
            return ok
        """.trimIndent())
        assertFalse("Cyclic reference must be rejected", cycleRes.toboolean())

        // 2. Depth > 32 rejected
        val depthRes = rt.evalInMod("mod_limits", """
            local w = tessellate.getWorldScratchpad()
            local cur = w
            for i = 1, 35 do
                cur.next = {}
                cur = cur.next
            end
            local ok = pcall(function() tessellate.saveWorldScratchpad() end)
            w.next = nil
            return ok
        """.trimIndent())
        assertFalse("Nesting depth > 32 must be rejected", depthRes.toboolean())

        // 3. Entries > 10,000 rejected (populate Kotlin table directly to stay under 500-instruction hook)
        val scratchTbl = rt.getOrLoadWorldScratchpad("mod_limits") as LuaTable
        for (i in 1..10_005) {
            scratchTbl.set("k$i", i)
        }
        val entryOverflowOk = try {
            rt.saveWorldScratchpad("mod_limits")
            true
        } catch (_: Throwable) {
            false
        }
        assertFalse("Exceeding 10,000 entries must be rejected", entryOverflowOk)

        // 4. Size > 4 MiB rejected
        val hugeTbl = rt.getOrLoadWorldScratchpad("mod_limits") as LuaTable
        for (k in hugeTbl.keys()) hugeTbl.set(k, org.luaj.vm2.LuaValue.NIL)
        val megChunk = "X".repeat(128 * 1024)
        for (i in 1..36) {
            hugeTbl.set("big_$i", megChunk)
        }
        val sizeOverflowOk = try {
            rt.saveWorldScratchpad("mod_limits")
            true
        } catch (_: Throwable) {
            false
        }
        assertFalse("Exceeding 4 MiB serialized limit must be rejected", sizeOverflowOk)
    }

    // =========================================================================
    // 9.2 Permission Reasoning, Unknown Permissions, Ultra-Tier & Upgrades
    // =========================================================================

    @Test
    fun testPermissionsJson_optionalAndMalformedReasons_andUnknownFailClosed() {
        val rawJson = """
            {
              "permissions": [
                {
                  "id": "world.modify",
                  "reason": "Modifies blocks\nfor\u0007 corruption\tmechanics."
                },
                {
                  "id": "world.read",
                  "reason": 12345
                },
                "camera.read",
                {
                  "id": "unknown.future.permission",
                  "reason": "Should fail closed"
                },
                {
                  "id": 999,
                  "reason": "Malformed id must not grant"
                }
              ]
            }
        """.trimIndent()

        val parsed = PermissionsJsonParser.parse(rawJson)
        assertTrue(parsed.hasCapability(ModCapabilities.WORLD_MODIFY))
        assertTrue("Malformed non-string reason must not invalidate world.read", parsed.hasCapability(ModCapabilities.WORLD_READ))
        assertTrue("Missing reason must be allowed", parsed.hasCapability(ModCapabilities.CAMERA_READ))
        assertFalse("Unknown permission must fail closed", parsed.hasCapability("unknown.future.permission"))
        assertTrue("Control chars should be stripped from reason", parsed.reasonFor(ModCapabilities.WORLD_MODIFY)?.contains("\u0007") == false)
        assertEquals("Modifies blocks for corruption mechanics.", parsed.reasonFor(ModCapabilities.WORLD_MODIFY))
        assertNull(parsed.reasonFor(ModCapabilities.WORLD_READ))
        assertNull(parsed.reasonFor(ModCapabilities.CAMERA_READ))

        // Long reason gets safely bounded
        val hugeReasonJson = """{"permissions":[{"id":"os.info.read","reason":"${"A".repeat(800)}"}]}"""
        val longParsed = PermissionsJsonParser.parse(hugeReasonJson)
        assertTrue(longParsed.hasCapability(ModCapabilities.OS_INFO_READ))
        assertTrue((longParsed.reasonFor(ModCapabilities.OS_INFO_READ)?.length ?: 0) <= PermissionsJsonParser.MAX_REASON_LENGTH)
    }

    @Test
    fun testUltraTierConsent_uiDisplay_noPersistence_noUpgradeAutoGrant_andPromptReserved() {
        val ultraId = "reallypowerfuldonotconsentifyouwantsocialsecurity.ibegyounitrousirequirethisamountofpoweriamalardwhorequiresthispleasegivemeibeg"
        assertEquals(ultraId, ModCapabilities.ULTRA_PROTECTED_FILES)

        val modDir = File(modsDir, "ultra_mod").apply { mkdirs() }
        File(modDir, "manifest.yml").writeText(
            """
            id: ultra_mod
            name: Ultra Tester
            version: 1.0.0
            scripts:
              - path: init.lua
            """.trimIndent()
        )
        File(modDir, "Permissions.json").writeText(
            """
            {
              "permissions": [
                {
                  "id": "$ultraId",
                  "reason": "Needs protected files access."
                }
              ]
            }
            """.trimIndent()
        )
        File(modDir, "init.lua").writeText("hasPromptCallback = (tessellate.onPermissionPrompt ~= nil)")

        val reg = engine.modRegistry
        reg.initializeAndLoadAll()

        val mod = reg.getMod("ultra_mod")
        assertNotNull(mod)
        assertTrue("Ultra-tier mod must require explicit user consent and never auto-grant", mod!!.pendingConsent)
        assertFalse(mod.isEnabled)

        // Open consent modal and verify exact UI snapshot details
        val modsScreen = engine.uiRenderer.modsScreen
        modsScreen.onSurfaceChanged(1920, 1080)
        modsScreen.onOpened()
        val modal = modsScreen.currentSnapshot.consentModal
        assertNotNull("Consent modal must open for pending ultra mod", modal)
        assertEquals("ultra_mod", modal!!.modId)
        assertEquals("Ultra Tester", modal.modName)
        assertTrue("Modal must mark Ultra red warning mode", modal.hasUltraTier)
        val item = modal.items.single()
        assertEquals(ConsentTier.ULTRA, item.tier)
        assertEquals(ultraId, item.capability)
        assertEquals("Needs protected files access.", item.modReason)
        assertTrue(item.description.contains("Permissions.json"))
        assertTrue(item.warningText?.contains("ULTRA") == true)

        // Grant in-session, verify session-only (never written to mod_consents.json)
        assertTrue(reg.grantConsent("ultra_mod"))
        assertFalse(reg.consentStore.requiresConsent("ultra_mod", setOf(ultraId)))
        assertNull("Ultra consent must never persist to disk", reg.consentStore.getStoredHash("ultra_mod"))

        val reloadedStore = ModConsentStore(reg.consentStore.consentsFile)
        assertTrue("After reload, Ultra consent must still be required", reloadedStore.requiresConsent("ultra_mod", setOf(ultraId)))

        // Normal mod upgrading to add Ultra (or new permissions) invalidates old grant
        reg.consentStore.recordConsent("upgrade_mod", setOf(ModCapabilities.WORLD_READ))
        assertFalse(reg.consentStore.requiresConsent("upgrade_mod", setOf(ModCapabilities.WORLD_READ)))
        assertTrue(
            "Upgrade adding settings.read must require re-consent",
            reg.consentStore.requiresConsent("upgrade_mod", setOf(ModCapabilities.WORLD_READ, ModCapabilities.SETTINGS_READ))
        )
        assertTrue(
            "Upgrade adding Ultra must never inherit or auto-grant",
            reg.consentStore.requiresConsent("upgrade_mod", setOf(ModCapabilities.WORLD_READ, ultraId))
        )

        // tessellate.onPermissionPrompt must remain unimplemented/absent per Section 3.3
        engine.luaModRuntime.loadMod("prompt_check", "promptExists = (tessellate.onPermissionPrompt ~= nil)")
        assertFalse(engine.luaModRuntime.evalInMod("prompt_check", "return promptExists").toboolean())
    }

    // =========================================================================
    // 9.3 Protected-File Filesystem Restrictions & Symlink Enforcement
    // =========================================================================

    @Test
    fun testProtectedFiles_blockedAcrossAllScopesSymlinksOperations_andUnlockedByUltraWithScope() {
        val rt = engine.luaModRuntime
        val modDir = File(modsDir, "fs_probe").apply { mkdirs() }
        val otherDir = File(modsDir, "other_mod").apply { mkdirs() }

        val targetManifest = File(modDir, "manifest.yml").apply { writeText("id: fs_probe\nname: Probe\n") }
        val targetPerms = File(modDir, "Permissions.json").apply { writeText("{\"permissions\":[]}") }
        val targetGranted = File(modDir, "granted.json").apply { writeText("{\"secret\":true}") }
        val targetConsent = File(modDir, "consent.json").apply { writeText("{\"consent\":true}") }
        File(otherDir, "Permissions.json").writeText("{\"other\":true}")

        // Create symlink pointing to Permissions.json
        val sneakyLink = File(modDir, "innocent_notes.txt")
        if (!sneakyLink.exists()) {
            Files.createSymbolicLink(sneakyLink.toPath(), targetPerms.toPath())
        }

        // Load mod with ALL normal io scopes + symlink humiliation tier, WITHOUT Ultra
        rt.loadMod(
            modId = "fs_probe",
            luaSource = "local x = 1",
            manifestPermissions = ModManifestPermissions(
                capabilities = setOf(
                    ModCapabilities.FILES_IO,
                    ModCapabilities.FILES_IO_EXTRA,
                    ModCapabilities.FILES_IO_OTHERMODS,
                    ModCapabilities.FILES_IO_SYMLINKS
                )
            )
        )

        val blockedReads = listOf(
            "Permissions.json",
            "permissions.json",
            "./Permissions.json",
            "sub/../manifest.yml",
            "sub\\granted.json",
            "consent.json/",
            "innocent_notes.txt",
            File(otherDir, "Permissions.json").absolutePath
        )
        for (candidate in blockedReads) {
            val ok = rt.evalInMod("fs_probe", "local o = pcall(function() local f = io.open([[${candidate}]], 'r') end); return o")
            assertFalse("Protected path '$candidate' must fail without Ultra-tier even with files.io.extra/othermods/symlinks", ok.toboolean())
        }

        // Also test WRITE/CREATE/DELETE/REPLACE/RENAME via centralized authorizer
        val capsNoUltra: (String) -> Boolean = { cap -> rt.hasCapability("fs_probe", cap) }
        for (op in listOf(ModFsOperation.READ, ModFsOperation.WRITE, ModFsOperation.CREATE, ModFsOperation.DELETE, ModFsOperation.REPLACE)) {
            assertFalse(rt.filesystemAuthorizer.authorize("fs_probe", op, "Permissions.json", capsNoUltra).allowed)
            assertFalse(rt.filesystemAuthorizer.authorize("fs_probe", op, "innocent_notes.txt", capsNoUltra).allowed)
        }
        assertFalse(
            "Rename targeting protected destination must fail without Ultra",
            rt.filesystemAuthorizer.authorize("fs_probe", ModFsOperation.RENAME, "safe.txt", capsNoUltra, destinationRawPath = "manifest.yml").allowed
        )

        // Dangling symlink pointing to non-existent protected file (e.g. consent.json target that doesn't exist yet)
        val nonExistentProtected = File(otherDir, "consent.json").also { it.delete() }
        val danglingLink = File(modDir, "dangling_link.txt")
        val createdDangling = try {
            Files.createSymbolicLink(danglingLink.toPath(), nonExistentProtected.toPath())
            true
        } catch (_: Throwable) {
            false
        }
        if (createdDangling) {
            val openDanglingWrite = rt.evalInMod(
                "fs_probe",
                "return pcall(function() local f = io.open('dangling_link.txt', 'w') end)"
            ).toboolean()
            assertFalse("Dangling symlink targeting protected file must fail without Ultra", openDanglingWrite)
            assertFalse("Dangling protected target must never be created", nonExistentProtected.exists())
            danglingLink.delete()
        }

        // Ultra-tier ALONE (without files.io*) must NOT grant filesystem I/O
        rt.loadMod(
            modId = "ultra_only",
            luaSource = "local x = 1",
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.ULTRA_PROTECTED_FILES))
        )
        assertFalse(
            "Ultra-tier alone without files.io must still fail io.open",
            rt.evalInMod("ultra_only", "local o = pcall(function() io.open('Permissions.json', 'r') end); return o").toboolean()
        )

        // Ultra-tier + files.io allows mod's own protected files
        rt.restoreCapabilities(
            "fs_probe",
            ModManifestPermissions(
                capabilities = setOf(
                    ModCapabilities.FILES_IO,
                    ModCapabilities.ULTRA_PROTECTED_FILES
                )
            )
        )
        val allowedRead = rt.evalInMod("fs_probe", """
            local f = io.open("granted.json", "r")
            local text = f:read("*a")
            f:close()
            return text
        """.trimIndent()).tojstring()
        assertTrue(allowedRead.contains("secret"))

        // Still blocked from other mod's Permissions.json when only files.io is held
        val otherModDenied = rt.evalInMod(
            "fs_probe",
            "return pcall(function() io.open([[${File(otherDir, "Permissions.json").absolutePath}]], 'r') end)"
        )
        assertFalse("Ultra + files.io must still respect mod directory boundary", otherModDenied.toboolean())

        // TDD-033.5 Part E3: runtime revocation is forbidden and throws IllegalStateException
        var revokeThrew = false
        try {
            rt.revokeCapability("fs_probe", ModCapabilities.ULTRA_PROTECTED_FILES)
        } catch (_: IllegalStateException) {
            revokeThrew = true
        }
        assertTrue("Runtime revocation must be forbidden and throw IllegalStateException", revokeThrew)
        assertTrue(targetManifest.exists() && targetConsent.exists() && targetGranted.exists())
    }

    // =========================================================================
    // 9.4 Settings, OS Info, and Game Info APIs
    // =========================================================================

    @Test
    fun testSettingsNativeGlobal_isolationValidationPersistence_andProtectedControls() {
        val rt = engine.luaModRuntime

        // 1. Ordinary read/modify only: can read/set ordinary settings, CANNOT read/modify debug settings or protected settings
        rt.loadMod(
            modId = "settings_ordinary",
            luaSource = "local x = 1",
            manifestPermissions = ModManifestPermissions(
                capabilities = setOf(ModCapabilities.SETTINGS_READ, ModCapabilities.SETTINGS_MODIFY)
            )
        )

        val initialFov = rt.evalInMod("settings_ordinary", "return settings.get('tessellate:fov')").todouble()
        assertTrue(initialFov in 30.0..110.0)

        assertTrue(rt.evalInMod("settings_ordinary", "return settings.set('tessellate:fov', 85)").toboolean())
        assertEquals(85.0, engine.currentSettings.fov.toDouble(), 0.01)

        // Reload persisted settings from disk to prove persistence integration
        engine.settingsManager.lastSaveJob?.let { job -> kotlinx.coroutines.runBlocking { job.join() } }
        val reloaded = engine.settingsManager.loadSettingsBlocking()
        assertEquals(85f, reloaded.fov, 0.01f)

        // Invalid range or wrong type rejected cleanly without corrupting value
        assertFalse(rt.evalInMod("settings_ordinary", "return pcall(function() settings.set('tessellate:fov', 999) end)").toboolean())
        assertFalse(rt.evalInMod("settings_ordinary", "return pcall(function() settings.set('tessellate:fov', 'bad') end)").toboolean())
        assertFalse(rt.evalInMod("settings_ordinary", "return pcall(function() settings.set('tessellate:view_bobbing', 'not_bool') end)").toboolean())
        assertEquals(85f, engine.currentSettings.fov, 0.01f)

        // Ordinary permissions cannot touch debug settings
        assertFalse(rt.evalInMod("settings_ordinary", "return pcall(function() return settings.get('tessellate:debug_hud') end)").toboolean())
        assertFalse(rt.evalInMod("settings_ordinary", "return pcall(function() return settings.set('tessellate:debug_hud', true) end)").toboolean())

        // Protected settings / security controls remain unmodifiable even with both ordinary + debug modify
        rt.restoreCapabilities(
            "settings_ordinary",
            ModManifestPermissions(
                capabilities = setOf(
                    ModCapabilities.SETTINGS_READ,
                    ModCapabilities.SETTINGS_MODIFY,
                    ModCapabilities.SETTINGS_DEBUG_READ,
                    ModCapabilities.SETTINGS_DEBUG_MODIFY
                )
            )
        )
        assertFalse(
            "Protected security flag enable_debug_options must not be mod-editable",
            rt.evalInMod("settings_ordinary", "return pcall(function() settings.set('tessellate:enable_debug_options', true) end)").toboolean()
        )
        assertFalse(
            "Protected cheat command debug_flight must not be mod-editable",
            rt.evalInMod("settings_ordinary", "return pcall(function() settings.set('tessellate:debug_flight', true) end)").toboolean()
        )
        assertFalse(
            "Protected action button reset_settings must not be mod-editable",
            rt.evalInMod("settings_ordinary", "return pcall(function() settings.set('tessellate:reset_settings', true) end)").toboolean()
        )

        // Debug modify succeeds on non-protected debug setting (e.g. showDebugHud)
        assertTrue(rt.evalInMod("settings_ordinary", "return settings.set('tessellate:debug_hud', true)").toboolean())
        assertTrue(rt.evalInMod("settings_ordinary", "return settings.get('tessellate:debug_hud')").toboolean())

        // Debug-read only mod cannot modify debug settings or read ordinary settings
        rt.loadMod(
            modId = "debug_read_only",
            luaSource = "local x = 1",
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.SETTINGS_DEBUG_READ))
        )
        assertTrue(rt.evalInMod("debug_read_only", "return settings.get('tessellate:debug_hud')").toboolean())
        assertFalse(rt.evalInMod("debug_read_only", "return pcall(function() return settings.get('tessellate:fov') end)").toboolean())
        assertFalse(rt.evalInMod("debug_read_only", "return pcall(function() settings.set('tessellate:debug_hud', false) end)").toboolean())
        assertFalse(rt.evalInMod("debug_read_only", "return pcall(function() return settings.list('bogus_scope') end)").toboolean())
    }

    @Test
    fun testOsInfoAndGameInfoGlobals_permissionIsolationAndSafeFields() {
        val rt = engine.luaModRuntime
        openTestWorld("info_world")

        rt.loadMod("no_info", "local x = 1", manifestPermissions = ModManifestPermissions())
        assertFalse(rt.evalInMod("no_info", "return pcall(function() return os.getInfo() end)").toboolean())
        assertFalse(rt.evalInMod("no_info", "return pcall(function() return game.getInfo() end)").toboolean())
        assertFalse(rt.evalInMod("no_info", "return pcall(function() return game.getFullInfo() end)").toboolean())

        rt.loadMod(
            modId = "basic_info",
            luaSource = "local x = 1",
            manifestPermissions = ModManifestPermissions(
                capabilities = setOf(ModCapabilities.OS_INFO_READ, ModCapabilities.GAME_INFO_READ)
            )
        )

        val osName = rt.evalInMod("basic_info", "local i = os.getInfo(); return i.name .. '|' .. i.architecture .. '|' .. i.runtime").tojstring()
        assertTrue(osName.startsWith("Android|"))
        assertTrue(rt.evalInMod("basic_info", "return os.getInfo().homeDir == nil and os.getInfo().androidId == nil").toboolean())

        assertTrue(rt.evalInMod("basic_info", "local g = game.getInfo(); return g.platform == 'Android' and g.inWorld == true").toboolean())
        assertFalse("game.info.read must NOT grant game.getFullInfo()",
            rt.evalInMod("basic_info", "return pcall(function() return game.getFullInfo() end)").toboolean())

        rt.loadMod(
            modId = "full_info",
            luaSource = "local x = 1",
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.GAME_INFO_FULL_READ))
        )
        assertTrue(rt.evalInMod("full_info", """
            local f = game.getFullInfo()
            return f.world ~= nil and f.world.name == 'info_world' and f.renderer ~= nil and type(f.renderDistance) == 'number'
        """.trimIndent()).toboolean())
        assertFalse("game.info.full.read must NOT grant world.modify",
            rt.evalInMod("full_info", "return pcall(function() world.setBlock(0, 10, 0, 'tessellate:dirt') end)").toboolean())
    }

    // =========================================================================
    // 9.5 Logging, UI Alerts, and Android Logcat APIs
    // =========================================================================

    @Test
    fun testLoggingModIsolation_rateLimits_andSizeLimits() {
        val rt = engine.luaModRuntime
        rt.loadMod(
            modId = "log_alpha",
            luaSource = "local x = 1",
            manifestPermissions = ModManifestPermissions(
                capabilities = setOf(ModCapabilities.LOGS_WRITE, ModCapabilities.LOGS_READ, ModCapabilities.LOGS_READ_LIVE)
            )
        )
        rt.loadMod(
            modId = "log_beta",
            luaSource = "local x = 1",
            manifestPermissions = ModManifestPermissions(
                capabilities = setOf(ModCapabilities.LOGS_WRITE, ModCapabilities.LOGS_READ, ModCapabilities.LOGS_READ_LIVE)
            )
        )

        assertTrue(rt.evalInMod("log_alpha", "return logging.info('World loaded')").toboolean())
        assertTrue(rt.evalInMod("log_alpha", "return logging.warn('Missing texture')").toboolean())
        assertTrue(rt.evalInMod("log_alpha", "return logging.error('Entity init failed')").toboolean())
        assertTrue(rt.evalInMod("log_beta", "return logging.info('Beta secret entry')").toboolean())

        val alphaStored = rt.evalInMod("log_alpha", "return table.concat(logging.read(), '\\n')").tojstring()
        val alphaLive = rt.evalInMod("log_alpha", "return table.concat(logging.readLive(), '\\n')").tojstring()
        assertTrue(alphaStored.contains("[INFO] World loaded"))
        assertTrue(alphaStored.contains("[WARN] Missing texture"))
        assertTrue(alphaStored.contains("[ERROR] Entity init failed"))
        assertFalse("Mod alpha must never see mod beta's logs", alphaStored.contains("Beta secret entry"))
        assertFalse("Mod alpha live stream must never see mod beta's logs", alphaLive.contains("Beta secret entry"))

        // Rate limit & size limit checks via ModLoggingManager
        var nowMs = 1_000L
        val boundedLogger = ModLoggingManager(
            baseFilesDir = baseFilesDir,
            timeProvider = { nowMs },
            maxLogFileBytes = 256L,
            maxLiveBufferEntries = 5,
            maxEntriesPerWindow = 3,
            rateLimitWindowMs = 1_000L
        )
        assertTrue(boundedLogger.writeLog("rate_mod", ModLogLevel.INFO, "1").success)
        assertTrue(boundedLogger.writeLog("rate_mod", ModLogLevel.INFO, "2").success)
        assertTrue(boundedLogger.writeLog("rate_mod", ModLogLevel.INFO, "3").success)
        assertFalse("4th log inside 1s window should be rate-limited", boundedLogger.writeLog("rate_mod", ModLogLevel.INFO, "4").success)

        // Advance past window and exceed file byte cap to verify rotation
        nowMs = 3_000L
        for (i in 1..6) {
            if (i % 3 == 1) nowMs += 1_500L
            boundedLogger.writeLog("rate_mod", ModLogLevel.INFO, "line_$i " + "z".repeat(48))
        }
        assertTrue(boundedLogger.getModLogFile("rate_mod").length() <= 256L)
        assertTrue(boundedLogger.readLiveLogs("rate_mod", 10).size <= 5)
    }

    @Test
    fun testUiAlert_noLoggingPermissionRequired_lengthRateQueueAndAutoDismiss() {
        val rt = engine.luaModRuntime
        rt.loadMod(
            modId = "alert_only_mod",
            luaSource = "local x = 1",
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.UI_ALERT))
        )

        // Must succeed WITHOUT logs.write
        assertFalse(rt.hasCapability("alert_only_mod", ModCapabilities.LOGS_WRITE))
        assertTrue(rt.evalInMod("alert_only_mod", "return logging.alert('Attention please!')").toboolean())
        assertEquals(1, engine.modAlertManager.getActiveAlerts().size)
        assertEquals("Attention please!", engine.modAlertManager.getActiveAlerts().first().message)

        // Deterministic time verification for length cap, rate limit, queue bound, and auto-dismiss
        var clock = 10_000L
        val mgr = ModAlertManager(
            timeProvider = { clock },
            maxMessageLength = 50,
            maxQueueSize = 3,
            alertDurationMs = 3_000L,
            rateLimitWindowMs = 5_000L,
            maxAlertsPerWindow = 2
        )
        assertFalse("Oversized alert must be rejected", mgr.postAlert("m1", "Mod1", "X".repeat(80)).accepted)
        assertTrue(mgr.postAlert("m1", "Mod1", "First").accepted)
        assertTrue(mgr.postAlert("m1", "Mod1", "Second").accepted)
        assertFalse("Rate limit must block 3rd call from same mod", mgr.postAlert("m1", "Mod1", "Third").accepted)
        assertTrue(mgr.postAlert("m2", "Mod2", "Other mod").accepted)
        assertFalse("Queue bound must prevent > 3 alerts", mgr.postAlert("m3", "Mod3", "Overflow").accepted)
        assertEquals(3, mgr.getActiveAlerts().size)

        // Advance time past alertDurationMs -> all expire and auto-dismiss
        clock += 3_500L
        assertTrue("Expired alerts must auto-dismiss", mgr.getActiveAlerts().isEmpty())
    }

    @Test
    fun testLogcatReadLive_consentRedactionAndUnavailableFallback() {
        val rt = engine.luaModRuntime

        rt.loadMod("logcat_denied", "local x = 1", manifestPermissions = ModManifestPermissions())
        assertFalse(rt.evalInMod("logcat_denied", "return pcall(function() return logging.readLogcat() end)").toboolean())

        rt.loadMod(
            modId = "logcat_reader_mod",
            luaSource = "local x = 1",
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.LOGCAT_READ_LIVE))
        )

        engine.logcatReader.clear()
        engine.logcatReader.ingestLogcatLine("12-16 10:00:00.123  123  456 I TessellateCore: Starting auth Bearer supersecrettoken123 user@example.com password=hunter2")
        engine.logcatReader.ingestLogcatLine("12-16 10:00:00.200  123  456 W ModLoader: Normal mod warning line")

        val output = rt.evalInMod("logcat_reader_mod", """
            local lines, status = logging.readLogcat(10)
            return #lines .. '|' .. tostring(status.available) .. '|' .. table.concat(lines, '\n')
        """.trimIndent()).tojstring()
        assertTrue(output.startsWith("2|true|"))
        assertTrue("Sensitive bearer/password/email should be redacted", output.contains("[REDACTED]"))
        assertFalse(output.contains("supersecrettoken123"))
        assertFalse(output.contains("hunter2"))
        assertFalse(output.contains("user@example.com"))
        assertTrue(output.contains("Normal mod warning line"))

        // Graceful unavailable Logcat handling (failing process factory)
        val unavailableReader = TessellateLogcatReader(
            processFactory = {
                object : Process() {
                    override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
                    override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
                    override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
                    override fun waitFor(): Int = 1
                    override fun exitValue(): Int = 1
                    override fun destroy() = Unit
                    init {
                        throw SecurityException("READ_LOGS denied")
                    }
                }
            }
        )
        unavailableReader.start()
        Thread.sleep(100)
        val snap = rt.loggingManager.readLiveLogcat(unavailableReader, 20)
        assertFalse("Unavailable logcat reader should report available=false without throwing", snap.available)
        assertTrue(snap.lines.isEmpty())
    }
}

private typealias ModLogLevel = com.nitrous.tessellate.modding.ModLogLevel
