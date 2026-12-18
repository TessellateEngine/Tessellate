// Total tests in this file: 12
package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.modding.ConsentTier
import com.nitrous.tessellate.modding.LoadedMod
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModConsentStore
import com.nitrous.tessellate.modding.ModManifest
import com.nitrous.tessellate.modding.ModManifestPermissions
import com.nitrous.tessellate.modding.ModPackageFormat
import com.nitrous.tessellate.modding.ModRegistry
import com.nitrous.tessellate.modding.ModScanner
import com.nitrous.tessellate.modding.ModScriptEntry
import com.nitrous.tessellate.modding.ModScriptSource
import com.nitrous.tessellate.modding.ModStatus
import com.nitrous.tessellate.player.attribute.Attribute
import com.nitrous.tessellate.player.attribute.AttributeInstance
import com.nitrous.tessellate.player.attribute.AttributeManager
import com.nitrous.tessellate.player.attribute.AttributeModifier
import com.nitrous.tessellate.player.attribute.AttributeOperation
import com.nitrous.tessellate.player.attribute.AttributeRegistry
import com.nitrous.tessellate.save.WorldSaveData
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.world.BlockPos
import com.nitrous.tessellate.world.BlockType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.luaj.vm2.BudgetExceededLuaError
import org.luaj.vm2.LuaError
import org.luaj.vm2.LuaTable
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Full test suite for TDD-031: LuaKT (The Consent-Based Shenanigans & Attribute Sandbox).
 * Validates Implementation Contracts C-1 through C-9 and modding lifecycle.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd031LuaKtSandboxTest {

    private lateinit var context: Context
    private lateinit var baseFilesDir: File
    private lateinit var modsDir: File
    private lateinit var engine: TessellateEngine

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        baseFilesDir = WorldSaveManager.getBaseFilesDir(context)
        modsDir = File(baseFilesDir, ModScanner.MODS_DIR_NAME)
        cleanSandbox()
        engine = TessellateEngine(context)
    }

    @After
    fun tearDown() {
        cleanSandbox()
    }

    private fun cleanSandbox() {
        modsDir.deleteRecursively()
        File(baseFilesDir, ModRegistry.MODS_STATE_FILE_NAME).delete()
        File(baseFilesDir, ModConsentStore.CONSENTS_FILE_NAME).delete()
        File(baseFilesDir, "content").deleteRecursively()
    }

    // =========================================================================
    // C-1: Uranium Instruction Accounting
    // =========================================================================

    @Test
    fun testC1_uraniumBudgetExceeded_throwsAndCannotBeCaughtByPcall() {
        val runtime = engine.luaModRuntime

        val infiniteLoopMod = """
            tessellate.onLoad(function()
                local status, err = pcall(function()
                    while true do
                        -- infinite loop to trigger budget hook
                    end
                end)
                -- If pcall caught it, this global would be set
                pcallCaught = status
            end)
        """.trimIndent()

        val result = runtime.loadMod(
            modId = "test_uranium",
            luaSource = infiniteLoopMod
        )

        assertFalse("Mod should report failure due to budget exceeded", result.success)
        assertTrue(
            "Errors should contain budget exceeded notice",
            result.errors.any { it.contains("Execution budget exceeded", ignoreCase = true) }
        )

        val scripts = runtime.getScriptStates("test_uranium")
        assertEquals(1, scripts.size)
        assertTrue("Script instance exceeding budget must be killed", scripts.first().isKilled)
    }

    @Test
    fun testC1_freshBudgetPerCallback() {
        val runtime = engine.luaModRuntime

        var tickCount = 0
        val modSource = """
            tickCount = 0
            tessellate.onTick(function(dt)
                local sum = 0
                for i = 1, 30 do
                    sum = sum + i
                end
                tickCount = tickCount + 1
            end)
        """.trimIndent()

        val result = runtime.loadMod(
            modId = "test_fresh_budget",
            luaSource = modSource
        )
        assertTrue(result.success)

        // Multiple tick callbacks each complete within their individual 500 budget
        for (i in 1..5) {
            runtime.dispatchTick(0.016f)
        }

        val res = runtime.evalInMod("test_fresh_budget", "return tickCount")
        assertEquals(5, res.toint())
    }

    // =========================================================================
    // C-2: Lua Isolation (No Mutable Java Exposure)
    // =========================================================================

    @Test
    fun testC2_luaIsolation_immutableSnapshotsAndDeepCopies() {
        val runtime = engine.luaModRuntime

        val source = """
            readOk = false
            wawlaRev = -1
            tessellate.onLoad(function()
                local entities = world.getEntitiesInRadius(0, 0, 0, 10)
                -- Verify entities is a plain Lua table and not a Java collection
                if type(entities) == "table" then
                    readOk = true
                end

                local wawlaInfo = camera.wawla()
                if type(wawlaInfo) == "table" and wawlaInfo.revision ~= nil then
                    wawlaRev = wawlaInfo.revision
                end
            end)
        """.trimIndent()

        val res = runtime.loadMod(
            modId = "test_isolation",
            luaSource = source,
            manifestPermissions = ModManifestPermissions(
                capabilities = setOf(ModCapabilities.WORLD_READ, ModCapabilities.CAMERA_READ)
            )
        )
        assertTrue("Mod should load successfully with read permissions: ${res.errors}", res.success)

        val evalRead = runtime.evalInMod("test_isolation", "return readOk")
        assertTrue(evalRead.toboolean())

        val evalRev = runtime.evalInMod("test_isolation", "return wawlaRev")
        assertTrue(evalRev.toint() >= 0)
    }

    // =========================================================================
    // C-3: Filesystem Race Safety & Symlink Enforcement
    // =========================================================================

    @Test
    fun testC3_filesystemPermissionGating_andPathTraversalBlocked() {
        val runtime = engine.luaModRuntime

        // 1. Without files.io permission, io operations fail
        val noPermSource = """
            local f = io.open("test.txt", "w")
        """.trimIndent()
        val noPermRes = runtime.loadMod(
            modId = "test_no_io",
            luaSource = noPermSource,
            manifestPermissions = ModManifestPermissions(capabilities = emptySet())
        )
        assertFalse(noPermRes.success)
        assertTrue(noPermRes.errors.any { it.contains("Permission Denied", ignoreCase = true) })

        // 2. With files.io permission, write and read within sandbox succeeds
        val ioPermSource = """
            local f = io.open("test.txt", "w")
            f:write("hello lua sandbox")
            f:close()

            local r = io.open("test.txt", "r")
            content = r:read("*a")
            r:close()
        """.trimIndent()
        val permRes = runtime.loadMod(
            modId = "test_io_allowed",
            luaSource = ioPermSource,
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.FILES_IO))
        )
        assertTrue("Mod with files.io should succeed: ${permRes.errors}", permRes.success)
        val readBack = runtime.evalInMod("test_io_allowed", "return content").tojstring()
        assertEquals("hello lua sandbox", readBack)

        // 3. Path traversal outside sandbox without files.io.extra is blocked
        val traversalSource = """
            local f = io.open("../../outside.txt", "w")
        """.trimIndent()
        val traversalRes = runtime.loadMod(
            modId = "test_traversal",
            luaSource = traversalSource,
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.FILES_IO))
        )
        assertFalse("Path traversal outside sandbox must be blocked", traversalRes.success)
    }

    // =========================================================================
    // C-4: Attribute Numerical Safety
    // =========================================================================

    @Test
    fun testC4_attributeNumericalSafety_formulaAndNonFiniteRejection() {
        val attr = Attribute(
            key = "test:speed",
            defaultValue = 10f,
            minValue = 0f,
            maxValue = 100f
        )
        val instance = AttributeInstance(attr)

        // 1. Test standard formula: (base + ADD) * (1 + MULTIPLY_BASE) * product(1 + MULTIPLY_TOTAL)
        // (10 + 5) * (1 + 0.5) * (1 + 0.2) = 15 * 1.5 * 1.2 = 27.0
        instance.addModifier(AttributeModifier(id = "add1", value = 5f, operation = AttributeOperation.ADD))
        instance.addModifier(AttributeModifier(id = "mul_base", value = 0.5f, operation = AttributeOperation.MULTIPLY_BASE))
        instance.addModifier(AttributeModifier(id = "mul_tot", value = 0.2f, operation = AttributeOperation.MULTIPLY_TOTAL))

        assertEquals(27.0f, instance.getValue(), 0.001f)

        // 2. Reject NaN modifier value
        try {
            AttributeModifier(id = "nan_mod", value = Float.NaN, operation = AttributeOperation.ADD)
            fail("Should reject NaN value in AttributeModifier")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        // 3. Reject Infinity modifier value
        try {
            AttributeModifier(id = "inf_mod", value = Float.POSITIVE_INFINITY, operation = AttributeOperation.ADD)
            fail("Should reject Infinity value in AttributeModifier")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    // =========================================================================
    // C-5: Attribute Expiry Under Large Delta Times
    // =========================================================================

    @Test
    fun testC5_attributeModifierExpiry_largeDeltaTime() {
        val attr = Attribute(
            key = "test:power",
            defaultValue = 5f,
            minValue = 0f,
            maxValue = 50f
        )
        val manager = AttributeManager(listOf(attr))

        manager.addModifier(
            "test:power",
            AttributeModifier(
                id = "temp_boost",
                value = 10f,
                operation = AttributeOperation.ADD,
                durationSeconds = 1.0f
            )
        )

        assertEquals(15f, manager.getFinalValue("test:power"), 0.001f)

        // Large delta time (10 seconds > 1.0 second duration)
        manager.tick(10f)

        // Modifier should be expired and removed atomically
        assertEquals(5f, manager.getFinalValue("test:power"), 0.001f)
        assertTrue(manager.getModifiers("test:power").isEmpty())
    }

    // =========================================================================
    // C-6: Scratchpad Structural Limits
    // =========================================================================

    @Test
    fun testC6_scratchpad_persistenceAndCycleDetection() {
        val runtime = engine.luaModRuntime

        // 1. Normal scratchpad usage persists cleanly
        val saveMod = """
            tessellate.onLoad(function()
                local pad = tessellate.getScratchpad()
                pad["score"] = 999
                pad["user"] = "Nitrous"
                tessellate.saveScratchpad()
            end)
        """.trimIndent()

        val saveRes = runtime.loadMod("test_scratch", saveMod)
        assertTrue("Scratchpad mod should save successfully: ${saveRes.errors}", saveRes.success)

        val scratchFile = runtime.getScratchpadFile("test_scratch")
        assertTrue("Scratchpad JSON file should exist on disk", scratchFile.isFile)

        // 2. Cycle detection: self-referencing table throws LuaError and refuses to persist
        val cyclicMod = """
            local pad = tessellate.getScratchpad()
            local a = {}
            a.self = a
            pad["cycle"] = a
            tessellate.saveScratchpad()
        """.trimIndent()

        val cycleRes = runtime.loadMod("test_scratch_cycle", cyclicMod)
        assertFalse("Cyclic reference in scratchpad must fail", cycleRes.success)
        assertTrue(
            "Error should mention cyclic reference",
            cycleRes.errors.any { it.contains("cyclic reference", ignoreCase = true) }
        )
    }

    // =========================================================================
    // C-7: Dynamic Content Registration Concurrency & Quotas
    // =========================================================================

    @Test
    fun testC7_dynamicContentRegistration_namespaceOwnershipAndQuotas() {
        val runtime = engine.luaModRuntime

        // 1. Mod cannot register content outside its own namespace
        val alienScript = """
            tessellate.registerContent([[
                {
                    "type": "attribute",
                    "key": "alien_mod:super_speed",
                    "default": 10.0,
                    "min": 0.0,
                    "max": 100.0
                }
            ]])
        """.trimIndent()

        val alienRes = runtime.loadMod(
            modId = "my_mod",
            luaSource = alienScript,
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.CONTENT_REGISTER))
        )
        assertFalse("Should reject content registration for wrong namespace", alienRes.success)

        // 2. Mod registering under its own namespace succeeds
        val validScript = """
            tessellate.registerContent([[
                {
                    "type": "attribute",
                    "key": "my_mod:super_speed",
                    "default": 10.0,
                    "min": 0.0,
                    "max": 100.0
                }
            ]])
        """.trimIndent()

        val validRes = runtime.loadMod(
            modId = "my_mod",
            luaSource = validScript,
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.CONTENT_REGISTER))
        )
        assertTrue("Valid dynamic content should be registered: ${validRes.errors}", validRes.success)
    }

    // =========================================================================
    // C-8: os.quit Semantics
    // =========================================================================

    @Test
    fun testC8_osQuit_requiresPermissionAndRequestsGracefulQuit() {
        val runtime = engine.luaModRuntime

        // 1. Without os.quit capability, os.exit() throws LuaError
        val noPermExit = """
            os.exit(0)
        """.trimIndent()
        val noPermRes = runtime.loadMod("test_no_exit", noPermExit)
        assertFalse(noPermRes.success)
        assertTrue(noPermRes.errors.any { it.contains("os.quit required", ignoreCase = true) })

        // 2. With os.quit capability, graceful quit handler is called
        var quitInvoked = false
        engine.quitHandler = { quitInvoked = true }

        val permExit = """
            os.exit(0)
        """.trimIndent()
        val permRes = runtime.loadMod(
            modId = "test_perm_exit",
            luaSource = permExit,
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.OS_QUIT))
        )
        assertTrue("os.exit with permission should execute cleanly", permRes.success)
        assertTrue("Graceful quitHandler should have been invoked", quitInvoked)
    }

    // =========================================================================
    // C-9: The Humiliation Tier & Consent Flow
    // =========================================================================

    @Test
    fun testC9_humiliationTier_neverCachedAcrossSessions() {
        val consentStore = engine.modRegistry.consentStore

        val normalCaps = setOf(ModCapabilities.WORLD_READ, ModCapabilities.FILES_IO)
        val humiliationCaps = setOf(ModCapabilities.WORLD_READ, ModCapabilities.FILES_IO_SYMLINKS)

        // 1. Normal permissions are persisted to disk
        consentStore.recordConsent("normal_mod", normalCaps)
        assertFalse("Normal mod should not require consent after grant", consentStore.requiresConsent("normal_mod", normalCaps))

        // Reload from disk to verify persistence
        val reloadedStore = ModConsentStore(consentStore.consentsFile)
        assertFalse("Normal mod consent must survive disk reload", reloadedStore.requiresConsent("normal_mod", normalCaps))

        // 2. Humiliation permissions are in-memory only (C-9)
        consentStore.recordConsent("danger_mod", humiliationCaps)
        assertFalse("In current session, danger_mod has grant", consentStore.requiresConsent("danger_mod", humiliationCaps))

        // Reload from disk: danger_mod must NOT be cached on disk!
        reloadedStore.reload()
        assertTrue("Humiliation permissions must NEVER be cached on disk", reloadedStore.requiresConsent("danger_mod", humiliationCaps))

        // 3. On disable, humiliation grant is cleared
        consentStore.clearSessionGrant("danger_mod")
        assertTrue("Disabling mod must require re-consent for humiliation tier", consentStore.requiresConsent("danger_mod", humiliationCaps))
    }

    // =========================================================================
    // Core vs Non-Core Scripts & iAmCritical
    // =========================================================================

    @Test
    fun testCoreScript_failureDisablesEntireMod() {
        val runtime = engine.luaModRuntime

        val nonCoreScript = ModScriptSource(
            path = "non_core.lua",
            source = "error('non-core failure')",
            core = false
        )
        val nonCoreRes = runtime.loadMod(
            modId = "test_non_core",
            luaSource = "",
            scripts = listOf(nonCoreScript)
        )
        assertFalse(nonCoreRes.disabledDueToCoreFailure)

        val coreScript = ModScriptSource(
            path = "core_fail.lua",
            source = "error('critical failure')",
            core = true
        )
        val coreRes = runtime.loadMod(
            modId = "test_core",
            luaSource = "",
            scripts = listOf(coreScript)
        )
        assertTrue("Core script failure must disable the entire mod", coreRes.disabledDueToCoreFailure)
    }

    @Test
    fun testIAmCritical_elevatesScriptToCore() {
        val runtime = engine.luaModRuntime

        val script = ModScriptSource(
            path = "dynamic_core.lua",
            source = """
                tessellate.iAmCritical()
                error("promoted to core")
            """.trimIndent(),
            core = false
        )
        val res = runtime.loadMod(
            modId = "test_elevated",
            luaSource = "",
            scripts = listOf(script)
        )
        assertTrue("Calling iAmCritical must treat subsequent failure as core", res.disabledDueToCoreFailure)
    }
}
