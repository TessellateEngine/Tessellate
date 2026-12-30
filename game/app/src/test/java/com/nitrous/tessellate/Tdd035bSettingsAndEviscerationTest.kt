package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.SettingsCode
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModManifestParser
import com.nitrous.tessellate.modding.ModManifestPermissions
import com.nitrous.tessellate.modding.ModScanner
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.ui.CharcoalSettingsRenderer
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

/**
 * Comprehensive TDD-035b Robolectric verification suite covering:
 * - Atomic mod settings registration (own island & vanilla tabs, closed 034.5 controls)
 * - Ownership stamping, ID normalization, cross-mod collision namespacing, and error codes
 * - Orphaned persistence bound to stable identity (never inherited by unrelated replacements)
 * - Manifest addonsAllowed parsing & permissions.yml evisceration
 * - Legacy capitalized Lua API removal & invocation-time capability enforcement
 * - RSO charcoal visual fidelity metrics & Apply / Undo / Close behavior
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd035bSettingsAndEviscerationTest {

    private lateinit var context: Context
    private lateinit var modsDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
        modsDir = File(WorldSaveManager.getBaseFilesDir(context), ModScanner.MODS_DIR_NAME)
        cleanup()
    }

    @After
    fun tearDown() {
        cleanup()
    }

    private fun cleanup() {
        SettingsManager.resolveSettingsFile(context).delete()
        File(WorldSaveManager.getBaseFilesDir(context), "settings.json.tmp").delete()
        File(WorldSaveManager.getBaseFilesDir(context), "settings.json.bak").delete()
        modsDir.deleteRecursively()
    }

    private fun awaitJob(job: Job?, timeoutMs: Long = 5000L) {
        if (job == null) return
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!job.isCompleted && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(5)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Expected Job to complete within ${timeoutMs}ms", job.isCompleted)
    }

    @Test
    fun `atomic registerSection rejects whole section when 5th setting is malformed`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            val res = engine.luaModRuntime.loadMod(
                modId = "atomic_mod",
                luaSource = """
                    local payload = '{"id":"bulk","name":"Bulk","settings":[' ..
                        '{"id":"s1","label":"S1","type":"toggle","default":true},' ..
                        '{"id":"s2","label":"S2","type":"slider","min":0,"max":10,"default":5},' ..
                        '{"id":"s3","label":"S3","type":"text_field","default":"hi"},' ..
                        '{"id":"s4","label":"S4","type":"color_picker","default":"#FF0000FF"},' ..
                        '{"id":"s5","label":"S5","type":"button"}' ..
                    ']}'
                    AtomicRes = settings.registerSection(payload)
                """.trimIndent(),
                manifestPermissions = ModManifestPermissions(
                    capabilities = setOf(ModCapabilities.SETTINGS_REGISTER_OWN)
                )
            )
            assertTrue(res.success)
            assertEquals(
                SettingsCode.INVALID_SETTING.code,
                engine.luaModRuntime.evalInMod("atomic_mod", "return AtomicRes.code").toint()
            )
            assertNull(engine.settingsRegistry.getCategory("atomic_mod:bulk"))
            for (i in 1..5) {
                assertNull("Setting s$i must NOT survive atomic failure", engine.settingsRegistry.getSetting("atomic_mod:s$i"))
            }
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `supports all 8 closed control types, stamps runtime owner, namespaces collisions, and enforces codes`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            val capsBoth = ModManifestPermissions(
                capabilities = setOf(ModCapabilities.SETTINGS_REGISTER_OWN, ModCapabilities.SETTINGS_REGISTER_VANILLA)
            )

            // Mod A registers all 8 closed control types + spoofed owner + colliding "Performance" section in Graphics
            val modA = engine.luaModRuntime.loadMod(
                modId = "moda",
                luaSource = """
                    local sec = '{"owner":"someoneelse","tab":"graphics","id":"Performance","name":"Performance","settings":[' ..
                        '{"id":"c_toggle","label":"Toggle","type":"toggle","default":true},' ..
                        '{"id":"c_slider","label":"Slider","type":"slider","min":0,"max":10,"step":1,"default":3},' ..
                        '{"id":"c_cycle","label":"Cycle","type":"cycling","options":["a","b"],"default":"a"},' ..
                        '{"id":"c_drop","label":"Drop","type":"dropdown","options":[{"value":"x","label":"X"},{"value":"y","label":"Y"}],"default":"y"},' ..
                        '{"id":"c_text","label":"Text","type":"text_field","default":"ok"},' ..
                        '{"id":"c_var","label":"Var","type":"variance","min":1,"max":5,"default":"1..5"},' ..
                        '{"id":"c_key","label":"Key","type":"keybind","device":"keyboard","default":"K"},' ..
                        '{"id":"c_color","label":"Color","type":"color_picker","default":"#00FF00FF"}' ..
                    ']}'
                    ResOk = settings.registerSection(sec)
                    ResDup = settings.registerSection('{"tab":"graphics","id":"performance","name":"Dup","settings":[]}')
                    ResBadTab = settings.registerSection('{"tab":"nonexistent_tab","id":"badtab","name":"Bad","settings":[]}')
                    ResMissingSec = settings.registerSetting('{"section":"nope_sec","id":"orphan","label":"Orphan","type":"toggle"}')
                    ResBadCtrl = settings.registerSetting('{"section":"performance","id":"sel","label":"Sel","type":"selector","options":["a"]}')
                """.trimIndent(),
                manifestPermissions = capsBoth
            )
            assertTrue(modA.success)
            assertEquals(ApiResultCode.OK.code, engine.luaModRuntime.evalInMod("moda", "return ResOk.code").toint())
            assertEquals(SettingsCode.DUPLICATE_ID.code, engine.luaModRuntime.evalInMod("moda", "return ResDup.code").toint())
            assertEquals(SettingsCode.INVALID_TAB.code, engine.luaModRuntime.evalInMod("moda", "return ResBadTab.code").toint())
            assertEquals(SettingsCode.SECTION_NOT_FOUND.code, engine.luaModRuntime.evalInMod("moda", "return ResMissingSec.code").toint())
            assertEquals(SettingsCode.INVALID_SETTING.code, engine.luaModRuntime.evalInMod("moda", "return ResBadCtrl.code").toint())
            assertEquals("moda", engine.settingsRegistry.getCategory("moda:performance")?.ownerModId)
            assertEquals(8, engine.luaModRuntime.modSettingsRegistration.getSettingIdsForMod("moda").size)

            // Mod B registers same local section name "Performance" into Graphics -> coexists cleanly
            val modB = engine.luaModRuntime.loadMod(
                modId = "modb",
                luaSource = """
                    ResB = settings.registerSection('{"tab":"Graphics","id":"PERFORMANCE","name":"Performance","settings":[{"id":"boost","label":"Boost","type":"toggle","default":false}]}')
                    ResMismatch = settings.registerSetting('{"section":"moda:performance","id":"evil","label":"Evil","type":"toggle"}')
                    local okReadWithoutCap = pcall(function() return settings.get("MODB:BOOST") end)
                    ReadWithoutCapOk = okReadWithoutCap
                """.trimIndent(),
                manifestPermissions = capsBoth
            )
            assertTrue(modB.success)
            assertEquals(ApiResultCode.OK.code, engine.luaModRuntime.evalInMod("modb", "return ResB.code").toint())
            assertEquals(SettingsCode.OWNER_MISMATCH.code, engine.luaModRuntime.evalInMod("modb", "return ResMismatch.code").toint())
            assertFalse("settings.get must require settings.read capability", engine.luaModRuntime.evalInMod("modb", "return ReadWithoutCapOk").toboolean())
            assertNotNull(engine.settingsRegistry.getCategory("moda:performance"))
            assertNotNull(engine.settingsRegistry.getCategory("modb:performance"))

            // Canonical case-insensitive lookup via settings.get/set when settings.read + settings.modify are granted
            engine.luaModRuntime.restoreCapabilities(
                "modb",
                ModManifestPermissions(
                    capabilities = setOf(
                        ModCapabilities.SETTINGS_REGISTER_OWN,
                        ModCapabilities.SETTINGS_REGISTER_VANILLA,
                        ModCapabilities.SETTINGS_READ,
                        ModCapabilities.SETTINGS_MODIFY
                    )
                )
            )
            assertTrue(engine.luaModRuntime.evalInMod("modb", """return settings.get("MODB:BOOST") == false""").toboolean())
            engine.luaModRuntime.evalInMod("modb", """settings.set("ModB:Boost", true)""")
            assertEquals(true, engine.settingsRegistry.getValue("modb:boost"))
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `orphaned mod persistence survives unload and binds strictly to stableIdentity`() {
        val modSource = """
            local res = settings.registerSection('{"id":"prefs","name":"Prefs","settings":[{"id":"turbo","label":"Turbo","type":"toggle","default":false}]}')
            assert(res.ok, res.detail or "prefs failed")
        """.trimIndent()
        val ownCap = ModManifestPermissions(capabilities = setOf(ModCapabilities.SETTINGS_REGISTER_OWN))

        // Session 1: mod registers & user enables turbo=true -> saved with stableIdentity "id:real-author-v1"
        val engine1 = TessellateEngine(context)
        awaitJob(engine1.initialSettingsLoadJob)
        try {
            engine1.luaModRuntime.loadMod("my_mod", modSource, manifestPermissions = ownCap, stableIdentity = "id:real-author-v1")
            assertTrue(engine1.settingsRegistry.setValue("my_mod:turbo", true, persist = true).isValid)
            awaitJob(engine1.settingsManager.lastSaveJob)
            assertEquals("true", engine1.currentSettings.modValues["my_mod:turbo"])
            assertEquals("id:real-author-v1", engine1.currentSettings.modValueOwners["my_mod:turbo"])
        } finally {
            engine1.worldScene.destroySession()
        }

        // Session 2: mod is absent (orphaned persistence retained on disk and re-saved untouched)
        val engine2 = TessellateEngine(context)
        awaitJob(engine2.initialSettingsLoadJob)
        try {
            assertEquals("true", engine2.currentSettings.modValues["my_mod:turbo"])
            assertEquals("id:real-author-v1", engine2.currentSettings.modValueOwners["my_mod:turbo"])
            engine2.settingsRegistry.resetToDefaults()
            awaitJob(engine2.settingsManager.lastSaveJob)
            assertEquals("true", engine2.currentSettings.modValues["my_mod:turbo"])
        } finally {
            engine2.worldScene.destroySession()
        }

        // Session 3: unrelated replacement claims same textual ID "my_mod" with DIFFERENT stableIdentity -> must NOT inherit!
        val engine3 = TessellateEngine(context)
        awaitJob(engine3.initialSettingsLoadJob)
        try {
            engine3.luaModRuntime.loadMod("my_mod", modSource, manifestPermissions = ownCap, stableIdentity = "id:impostor-v9")
            assertEquals(false, engine3.settingsRegistry.getValue("my_mod:turbo"))
        } finally {
            engine3.worldScene.destroySession()
        }

        // Session 4: original mod returns with matching stableIdentity -> DOES restore persisted true!
        val engine4 = TessellateEngine(context)
        awaitJob(engine4.initialSettingsLoadJob)
        try {
            engine4.luaModRuntime.loadMod("my_mod", modSource, manifestPermissions = ownCap, stableIdentity = "id:real-author-v1")
            assertEquals(true, engine4.settingsRegistry.getValue("my_mod:turbo"))
        } finally {
            engine4.worldScene.destroySession()
        }
    }

    @Test
    fun `manifest parses stable_id ignoring removed addonsAllowed while ModScanner ignores permissions yml`() {
        val manifest = ModManifestParser.parse(
            """
            id: addon_host
            name: Addon Host
            version: 1.0.0
            author: Alice
            stable_id: urn:tessellate:alice:addon_host
            addonsAllowed:
              settings: false
              content: true
            """.trimIndent()
        )
        assertEquals("urn:tessellate:alice:addon_host", manifest.stableIdentity)

        val modDir = File(modsDir, "legacy_mod").apply { mkdirs() }
        File(modDir, "manifest.yml").writeText(
            """
            id: legacy_mod
            name: Legacy Mod
            version: 1.0.0
            """.trimIndent()
        )
        File(modDir, "permissions.yml").writeText("permissions:\n  - player.cheats\n")
        File(modDir, "init.lua").writeText("LegacyLoaded = true")

        val discovered = ModScanner.scanModsDirectory(modsDir).single()
        assertFalse("permissions.yml must be ignored and not populate Permissions.json", discovered.hasPermissionsJson)
        assertTrue(discovered.manifest!!.permissions.capabilities.isEmpty())
    }

    @Test
    fun `invocation-time capability checks enforce revocation in callbacks and after unload`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            val res = engine.luaModRuntime.loadMod(
                modId = "cap_mod",
                luaSource = """
                    TickReadOk = false
                    TickReadErr = ""
                    DirectGlobalsNil = (Settings == nil and Commands == nil and Player == nil and World == nil and Renderer == nil and System == nil)
                    function onTick(dt)
                        local ok, err = pcall(function() settings.get("tessellate:fov") end)
                        TickReadOk = ok
                        TickReadErr = tostring(err or "")
                    end
                """.trimIndent(),
                manifestPermissions = ModManifestPermissions(
                    capabilities = setOf(ModCapabilities.SETTINGS_READ)
                )
            )
            assertTrue(res.success)
            assertTrue(engine.luaModRuntime.evalInMod("cap_mod", "return DirectGlobalsNil").toboolean())

            // Direct & callback succeed while capability is active
            engine.luaModRuntime.dispatchTick(0.016f)
            assertTrue(engine.luaModRuntime.evalInMod("cap_mod", "return TickReadOk").toboolean())

            // Runtime revokeCapability remains guarded per TDD-033.5 E3 (restart required)
            val revokeGuard = runCatching {
                engine.luaModRuntime.revokeCapability("cap_mod", ModCapabilities.SETTINGS_READ)
            }
            assertTrue(revokeGuard.exceptionOrNull() is IllegalStateException)

            // Updating active capability set takes effect immediately at invocation time (not cached in closure)
            engine.luaModRuntime.restoreCapabilities("cap_mod", ModManifestPermissions(capabilities = emptySet()))
            engine.luaModRuntime.dispatchTick(0.016f)
            assertFalse(engine.luaModRuntime.evalInMod("cap_mod", "return TickReadOk").toboolean())
            assertTrue(engine.luaModRuntime.evalInMod("cap_mod", "return TickReadErr").tojstring().contains("Permission Denied"))

            // Unload mod -> lifecycle gate denies capabilities immediately
            engine.luaModRuntime.restoreCapabilities(
                "cap_mod",
                ModManifestPermissions(capabilities = setOf(ModCapabilities.SETTINGS_READ))
            )
            engine.luaModRuntime.unloadMod("cap_mod")
            assertFalse(engine.luaModRuntime.hasCapability("cap_mod", ModCapabilities.SETTINGS_READ))
            assertTrue(engine.luaModRuntime.isModDisabled("cap_mod"))
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `RSO charcoal visual fidelity metrics, neutral theme, and Apply-Undo-Close footer work`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        engine.onSurfaceChanged(1920, 1080)
        try {
            assertTrue(CharcoalSettingsRenderer.VISUAL_ROW_HEIGHT >= 22)
            assertTrue(CharcoalSettingsRenderer.VISUAL_TAB_HEIGHT >= 22)
            assertTrue(CharcoalSettingsRenderer.TAB_HEADER_HEIGHT >= 18)
            assertTrue(CharcoalSettingsRenderer.GROUP_PADDING >= 4)
            assertTrue(CharcoalSettingsRenderer.TOUCH_TARGET_DP >= 48)
            assertTrue(CharcoalSettingsRenderer.VISUAL_CHECKBOX_SIZE >= 16)
            assertTrue(CharcoalSettingsRenderer.SELECTION_STRIPE_PX >= 2f)

            engine.openSettingsFrom(AppState.MENU)
            val screen = engine.uiRenderer.settingsScreen
            assertTrue(screen.settingsTheme.isCharcoalNeutral)

            val desktopMetrics = screen.computeResponsiveMetricsLocked(frameW = 1200, frameH = 720)
            val computedRailPx = (1200 * desktopMetrics.tabRailPercent) / 100
            assertTrue("Desktop rail must remain compact (was $computedRailPx)", computedRailPx <= 260)
            assertTrue("Desktop rail must stay <= 35% of frame (was ${desktopMetrics.tabRailPercent}%)", desktopMetrics.tabRailPercent <= 35)

            assertEquals("Apply", screen.applyButton.label)
            assertEquals("Undo", screen.undoButton.label)
            assertEquals("Close", screen.backButton.label)
            assertTrue(screen.applyButton.rect.height() >= 48f)
            assertTrue(screen.undoButton.rect.height() >= 48f)
            assertTrue(screen.backButton.rect.height() >= 48f)

            // Verify Undo reverts change & Apply advances undo baseline
            val initialFov = engine.currentSettings.fov
            assertTrue(engine.settingsRegistry.setValue("tessellate:fov", 95.0).isValid)
            assertEquals(95.0f, engine.currentSettings.fov, 1e-4f)

            assertTrue(screen.handleDynamicActionKey("settings_undo"))
            assertEquals(initialFov, engine.currentSettings.fov, 1e-4f)

            assertTrue(engine.settingsRegistry.setValue("tessellate:fov", 100.0).isValid)
            assertTrue(screen.handleDynamicActionKey("settings_apply"))
            assertTrue(screen.handleDynamicActionKey("settings_undo"))
            assertEquals(100.0f, engine.currentSettings.fov, 1e-4f)
        } finally {
            engine.worldScene.destroySession()
        }
    }
}
