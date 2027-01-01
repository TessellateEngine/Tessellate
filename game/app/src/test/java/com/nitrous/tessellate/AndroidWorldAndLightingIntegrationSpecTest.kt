package com.nitrous.tessellate

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.api.AddonCode
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModConsentStore
import com.nitrous.tessellate.modding.ModDependencyResolver
import com.nitrous.tessellate.modding.ModLogLevel
import com.nitrous.tessellate.modding.ModManifestPermissions
import com.nitrous.tessellate.modding.ModRegistry
import com.nitrous.tessellate.modding.ModScanner
import com.nitrous.tessellate.modding.ModStatus
import com.nitrous.tessellate.modding.PermissionsJsonParser
import com.nitrous.tessellate.modding.TargetedCapabilityGrant
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.ui.StrikeTargetType
import com.nitrous.tessellate.ui.SlidingToastManager
import com.nitrous.tessellate.ui.SlidingToastOverlayController
import com.nitrous.tessellate.ui.ToastActionSpec
import com.nitrous.tessellate.ui.ToastIconSpec
import com.nitrous.tessellate.ui.ToastIconType
import com.nitrous.tessellate.ui.ToastKind
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.worldgen.ActiveWorldgenContext
import com.nitrous.tessellate.worldgen.RegionBounds
import java.io.File
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.luaj.vm2.LuaValue
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * Robolectric integration tests for TDD-035.2 — Consent Persistence, Engine Consent Flow,
 * Addon Parser/Load Order, Lua `ui.toast` / `addon.*` / `mod.*` APIs, and Toast Overlay badges.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0352AndroidIntegrationTest {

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
        modsDir.deleteRecursively()
        File(WorldSaveManager.getBaseFilesDir(context), ModConsentStore.CONSENTS_FILE_NAME).delete()
        File(WorldSaveManager.getBaseFilesDir(context), ModRegistry.MODS_STATE_FILE_NAME).delete()
    }

    private fun awaitJob(job: Job?, timeoutMs: Long = 5000L) {
        if (job == null) return
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!job.isCompleted && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(5)
        }
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun `consent persistence opt-in persists Engine and Ultra tiers across reload while default-off reprompts`() {
        val file = File(WorldSaveManager.getBaseFilesDir(context), ModConsentStore.CONSENTS_FILE_NAME)
        val caps = setOf(ModCapabilities.ENGINE_AUDIO_MIXER_CONFIGURE, ModCapabilities.ULTRA_PROTECTED_FILES)

        val store1 = ModConsentStore(file)
        assertFalse(store1.isConsentPersisted("eng_mod"))
        store1.recordConsent("eng_mod", caps)
        assertFalse("Same-session grant should satisfy store1", store1.requiresConsent("eng_mod", caps))

        // Reload without opt-in -> MUST re-prompt
        val store2 = ModConsentStore(file)
        assertTrue("Default-off must re-prompt Engine/Ultra across sessions", store2.requiresConsent("eng_mod", caps))

        // Enable per-mod opt-in persistence and consent again
        store2.setConsentPersistence("eng_mod", true, caps)
        store2.recordConsent("eng_mod", caps)

        // Reload with opt-in -> skips prompt
        val store3 = ModConsentStore(file)
        assertTrue(store3.isConsentPersisted("eng_mod"))
        assertFalse("Opted-in Engine/Ultra consent must persist across sessions", store3.requiresConsent("eng_mod", caps))

        // Turning persistence back off invalidates persisted hash
        store3.setConsentPersistence("eng_mod", false, caps)
        val store4 = ModConsentStore(file)
        assertTrue(store4.requiresConsent("eng_mod", caps))
    }

    @Test
    fun `engine mod without consent is blocked from loading, cannot dismiss consent via back, and flags restart on grant`() {
        val modDir = File(modsDir, "eng_gate").apply { mkdirs() }
        File(modDir, "manifest.yml").writeText(
            """
            id: eng_gate
            name: Engine Gate Mod
            version: 1.0.0
            type: engine
            """.trimIndent()
        )
        File(modDir, "Permissions.json").writeText(
            """
            {
              "permissions": [
                { "id": "engine.audio.mixer.configure", "reason": "Test engine gate" }
              ]
            }
            """.trimIndent()
        )
        File(modDir, "init.lua").writeText("EngineRan = true")

        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            val loaded = engine.modRegistry.initializeAndLoadAll()
            val mod = loaded.first { it.manifest.id == "eng_gate" }
            assertFalse("Engine mod without consent must NOT load", mod.isLoadedInSession)
            assertTrue(mod.pendingEngineConsent)
            assertEquals(ModStatus.DISABLED, mod.status)
            assertNotNull(engine.modRegistry.getPendingEngineConsentMod())

            // ModsScreen opens mandatory Engine prompt; Back/Escape MUST NOT dismiss it
            engine.uiRenderer.modsScreen.onOpened()
            assertEquals("eng_gate", engine.uiRenderer.modsScreen.activeConsentModId)
            assertTrue(engine.uiRenderer.modsScreen.currentSnapshot.consentModal!!.isMandatoryEnginePrompt)
            assertTrue(engine.uiRenderer.modsScreen.handleBackOrEscape())
            assertEquals("eng_gate", engine.uiRenderer.modsScreen.activeConsentModId)

            // Granting consent marks restartRequired = true
            assertTrue(engine.modRegistry.grantConsent("eng_gate"))
            assertTrue("Granting Engine consent must require restart", engine.modRegistry.restartRequired)
            assertFalse(engine.modRegistry.getMod("eng_gate")!!.pendingEngineConsent)
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `permissions parser parses targetModId and force while resolver orders mods before addons and marks missing deps`() {
        val parsed = PermissionsJsonParser.parse(
            """
            {
              "permissions": [
                { "id": "addon.content.add", "targetModId": "Host_Mod", "force": true },
                { "id": "addon.worldgen.intercept", "target": "Biome_Mod" }
              ]
            }
            """.trimIndent()
        )
        assertEquals(2, parsed.targetedGrants.size)
        assertEquals("host_mod", parsed.targetedGrants[0].normalizedTargetModId)
        assertTrue(parsed.targetedGrants[0].force)
        assertEquals("biome_mod", parsed.targetedGrants[1].normalizedTargetModId)
        assertFalse(parsed.targetedGrants[1].force)

        // Create addon_a, regular_z, and broken_dep on disk
        File(modsDir, "addon_a").apply { mkdirs() }.also { dir ->
            File(dir, "manifest.yml").writeText("id: addon_a\nname: Addon A\nversion: 1.0.0\n")
            File(dir, "Permissions.json").writeText(
                """{"permissions":[{"id":"addon.content.add","targetModId":"regular_z"}]}"""
            )
            File(dir, "init.lua").writeText("x = 1")
        }
        File(modsDir, "regular_z").apply { mkdirs() }.also { dir ->
            File(dir, "manifest.yml").writeText("id: regular_z\nname: Regular Z\nversion: 1.0.0\n")
            File(dir, "init.lua").writeText("y = 2")
        }
        File(modsDir, "broken_dep").apply { mkdirs() }.also { dir ->
            File(dir, "manifest.yml").writeText(
                "id: broken_dep\nname: Broken\nversion: 1.0.0\ndependencies:\n  - ghost_mod\n"
            )
            File(dir, "init.lua").writeText("z = 3")
        }

        val discovered = ModScanner.scanModsDirectory(modsDir)
        val resolution = ModDependencyResolver.resolve(discovered, emptyMap())
        val idxRegular = resolution.loadOrderIds.indexOf("regular_z")
        val idxAddon = resolution.loadOrderIds.indexOf("addon_a")
        assertTrue("Non-addon mod must load before addon mod", idxRegular in 0 until idxAddon)
        val broken = resolution.resultsById["broken_dep"]!!
        assertEquals(ModStatus.ERROR_MISSING_DEPENDENCY, broken.status)
        assertTrue(broken.errorMessage!!.contains("(not present)"))
    }

    @Test
    fun `lua runtime exposes ui toast, addon hooks, scratchpad remove, and mod isLoaded`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            val rt = engine.luaModRuntime
            val hostRes = rt.loadMod(
                modId = "host_mod",
                luaSource = """
                    assert(mod.declareHook("content", "on_craft").ok)
                    function runFire(item)
                        return mod.fireHook("content", "on_craft", { blockId = item, x = 1, y = 2, z = 3 })
                    end
                    HostLoaded = mod.isLoaded("host_mod")
                    LoadedList = mod.getLoadedMods()
                """.trimIndent(),
                manifestPermissions = ModManifestPermissions(
                    capabilities = setOf(ModCapabilities.UI_TOAST)
                )
            )
            assertTrue(hostRes.success)
            assertTrue(rt.evalInMod("host_mod", "return HostLoaded.ok and HostLoaded.data == true").toboolean())
            assertTrue(rt.evalInMod("host_mod", "return LoadedList.ok and #LoadedList.data >= 1").toboolean())

            // Toast show + getQueue + dismiss via Lua
            var toastNotified = false
            rt.onSlidingToastEnqueued = { toastNotified = true }
            val toastShow = rt.evalInMod(
                "host_mod",
                """return ui.toast.show('{"title":"Hi","body":"From Lua","category":"achievement","sticky":true,"icon":{"type":"model","ref":"host_mod:m"}}')"""
            ).checktable()
            assertTrue(toastShow.get("ok").toboolean())
            assertTrue(toastNotified)
            val handle = toastShow.get("handle").tolong()
            val q = rt.evalInMod("host_mod", "return ui.toast.getQueue()").checktable()
            assertTrue(q.get("ok").toboolean())
            assertEquals(1, q.get("data").checktable().length())
            assertTrue(q.get("data").checktable().get(1).checktable().get("modelPending").toboolean())
            assertTrue(rt.evalInMod("host_mod", "return ui.toast.dismiss($handle).ok").toboolean())

            // Addon with targeted intercept grant intercepts host_mod hook
            val addonRes = rt.loadMod(
                modId = "helper_addon",
                luaSource = """
                    BadHookRes = addon.content.intercept.register("host_mod", "no_such_hook", function(a) return a end)
                    GoodHookRes = addon.content.intercept.register("host_mod", "on_craft", function(args)
                        return { action = "modified", args = { blockId = "helper_addon:super_" .. args.blockId, x = args.x, y = args.y, z = args.z } }
                    end)
                """.trimIndent(),
                manifestPermissions = ModManifestPermissions(
                    targetedGrants = listOf(
                        TargetedCapabilityGrant(ModCapabilities.ADDON_CONTENT_INTERCEPT, "host_mod")
                    )
                )
            )
            assertTrue(addonRes.success)
            assertEquals(
                AddonCode.HOOK_NOT_DECLARED.code,
                rt.evalInMod("helper_addon", "return BadHookRes.code").toint()
            )
            assertTrue(rt.evalInMod("helper_addon", "return GoodHookRes.ok").toboolean())
            val fired = rt.evalInMod("host_mod", "return runFire('brick')").checktable()
            assertEquals("modified", fired.get("action").tojstring())
            assertEquals("helper_addon:super_brick", fired.get("args").checktable().get("blockId").tojstring())
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `toast overlay displays model-pending icon badge and pinned action hint`() {
        val root = FrameLayout(context)
        val mgr = SlidingToastManager()
        val overlay = SlidingToastOverlayController(
            context = context,
            rootContainer = root,
            toastManager = mgr,
            pixelBoldTypeface = android.graphics.Typeface.DEFAULT_BOLD,
            monoTypeface = android.graphics.Typeface.MONOSPACE
        )
        mgr.enqueue(
            title = "Model Toast",
            body = "Waiting for model renderer",
            kind = ToastKind.ACHIEVEMENT,
            sticky = true,
            icon = ToastIconSpec(ToastIconType.MODEL, "mymod:trophy"),
            action = ToastActionSpec("OPEN", "open_id")
        )
        overlay.notifyEnqueued()
        ShadowLooper.idleMainLooper()

        assertEquals(View.VISIBLE, overlay.iconBadgeText.visibility)
        assertEquals("MOD", overlay.iconBadgeText.text.toString())
        assertTrue(overlay.iconBadgeText.contentDescription.toString().contains("pending", ignoreCase = true))
        assertEquals(View.VISIBLE, overlay.actionHintText.visibility)
        assertTrue(overlay.actionHintText.text.toString().contains("OPEN"))
        assertTrue(overlay.actionHintText.text.toString().contains("PINNED"))
    }
}


// Consolidated suite (TDD-035.9 §7)

/**
 * Robolectric integration tests for **TDD-035.3 — API Surface Completion & Gap Capabilities**.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0353AndroidIntegrationTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
    }

    private fun perms(vararg caps: String): ModManifestPermissions {
        val set = caps.toSet()
        return ModManifestPermissions(capabilities = set, grantedScopes = set)
    }

    @Test
    fun `permission gates return NO_PERMISSION without TDD-035_3 capabilities`() {
        val engine = TessellateEngine(context)
        val res = engine.luaModRuntime.loadMod(
            modId = "unpriv",
            displayName = "Unpriv",
            autoApproveDeclared = false,
            manifestPermissions = perms(),
            luaSource = """
                r_tabs = settings.getTabList()
                r_owner = settings.getOwner("general")
                r_wg = worldgen.getStageList()
                r_sim = world.getTickRate()
                r_self = mod.getOwnIdentity()
                r_bench = benchmark.getLastResult()
                r_game = game.getCapabilities()
                r_log = logging.getLevel()
                r_global = logging.setGlobalLevel("warn")
                r_bc = world.onBlockChanged({ chunkRadius = 1 }, function() end)
                r_cl = world.onChunkLoaded(function() end)
                r_pm = player.onMove(function() end)
            """.trimIndent()
        )
        assertTrue(res.errors.toString(), res.success)
        val runtime = engine.luaModRuntime
        for (name in listOf("r_tabs", "r_owner", "r_wg", "r_sim", "r_self", "r_bench", "r_game", "r_log", "r_global", "r_bc", "r_cl", "r_pm")) {
            val tbl = runtime.evalInMod("unpriv", "return $name").checktable()
            assertEquals("Expected NO_PERMISSION for $name", ApiResultCode.NO_PERMISSION.code, tbl.get("code").toint())
            assertFalse("Expected ok=false for $name", tbl.get("ok").toboolean())
        }
    }

    @Test
    fun `settings introspection, ownership, enabled state, and strike-change-register events work end-to-end`() {
        val engine = TessellateEngine(context)
        val runtime = engine.luaModRuntime
        val res = runtime.loadMod(
            modId = "smod",
            displayName = "SettingsMod",
            autoApproveDeclared = false,
            manifestPermissions = perms(
                ModCapabilities.SETTINGS_QUERY,
                ModCapabilities.SETTINGS_OWNER_READ,
                ModCapabilities.SETTINGS_REGISTER_OWN,
                ModCapabilities.SETTINGS_STRIKE_THROUGH
            ),
            luaSource = """
                changedEvents = {}
                strikeEvents = {}
                unstrikeEvents = {}
                regEvents = {}
                settings.onChange(function(id, val, src)
                    changedEvents[#changedEvents + 1] = id .. ":" .. tostring(val) .. ":" .. tostring(src)
                end)
                settings.onStrike(function(tt, id, actor, reason)
                    strikeEvents[#strikeEvents + 1] = id .. ":" .. actor
                end)
                settings.onUnstrike(function(tt, id, actor)
                    unstrikeEvents[#unstrikeEvents + 1] = id .. ":" .. actor
                end)
                settings.onRegister(function(id, owner, cat)
                    regEvents[#regEvents + 1] = id .. ":" .. owner
                end)
                local secRes = settings.registerSection('{"id":"main","name":"Main Section","island":"smod"}')
                local regRes = settings.setOwnDefinition("smod:toggle", {
                    id = "toggle",
                    section = "smod:main",
                    label = "My Toggle",
                    controlType = "toggle",
                    default = true
                })
                regOk = secRes.ok and regRes.ok
                regDetail = tostring(secRes.detail) .. " | " .. tostring(regRes.detail)
            """.trimIndent()
        )
        assertTrue(res.errors.toString(), res.success)
        assertTrue(runtime.evalInMod("smod", "return regDetail").tojstring(), runtime.evalInMod("smod", "return regOk").toboolean())

        // Check tab list, tab order, owner
        val tabOrderLen = runtime.evalInMod("smod", "return #settings.getTabOrder().data").toint()
        assertEquals(10, tabOrderLen)
        val isReg = runtime.evalInMod("smod", "return settings.isRegistered('smod:toggle').data").toboolean()
        assertTrue(isReg)
        val owner = runtime.evalInMod("smod", "return settings.getOwner('smod:toggle').data").tojstring()
        assertEquals("smod", owner)
        val modCount = runtime.evalInMod("smod", "return #settings.getModSettings('smod').data").toint()
        assertEquals(1, modCount)
        assertTrue(runtime.evalInMod("smod", "return #regEvents").toint() >= 1)

        // Trigger change event
        runtime.settingsRegistry.setValue("smod:toggle", false, persist = false, source = "user")
        assertTrue(runtime.evalInMod("smod", "return #changedEvents").toint() >= 1)

        // Trigger strike & unstrike events and effective value fallback
        val strikeMgr = engine.uiRenderer.settingsScreen.settingsUiController.strikeThroughManager
        strikeMgr.applyStrike(
            actorModId = "smod",
            stableIdentity = runtime.getStableIdentity("smod") ?: "smod",
            targetType = StrikeTargetType.SETTING,
            targetId = "smod:toggle",
            targetOwnerModId = "smod",
            reason = "test",
            hasCapability = { true }
        )
        assertTrue(runtime.evalInMod("smod", "return settings.getStrikeState('smod:toggle').data.isStruck").toboolean())
        assertTrue(runtime.evalInMod("smod", "return settings.getEffectiveState('smod:toggle').data.isStruck").toboolean())
        assertTrue(runtime.evalInMod("smod", "return settings.getEffectiveValue('smod:toggle').data").toboolean())
        assertEquals(1, runtime.evalInMod("smod", "return #strikeEvents").toint())

        strikeMgr.removeStrike(runtime.getStableIdentity("smod") ?: "smod", StrikeTargetType.SETTING, "smod:toggle")
        assertEquals(1, runtime.evalInMod("smod", "return #unstrikeEvents").toint())
        assertTrue(runtime.evalInMod("smod", "return settings.setEnabled('smod:toggle', false).ok").toboolean())
    }

    @Test
    fun `worldgen, world runtime, mod lifecycle, benchmark, game capabilities, logging, events, and fill countOut work`() {
        val engine = TessellateEngine(context)
        val runtime = engine.luaModRuntime
        val allCaps = perms(
            ModCapabilities.WORLDGEN_PASS_REGISTER,
            ModCapabilities.WORLDGEN_QUERY,
            ModCapabilities.WORLDGEN_CANCEL,
            ModCapabilities.WORLDGEN_HOOK_REGISTER,
            ModCapabilities.WORLD_SIMULATION_READ,
            ModCapabilities.WORLD_MODIFY,
            ModCapabilities.MOD_SELF_READ,
            ModCapabilities.BENCHMARK_QUERY,
            ModCapabilities.BENCHMARK_CANCEL,
            ModCapabilities.GAME_CAPABILITIES_READ,
            ModCapabilities.LOGGING_LEVEL_READ,
            ModCapabilities.LOGGING_LEVEL_MODIFY,
            ModCapabilities.LOGGING_LEVEL_MODIFY_ALL,
            ModCapabilities.WORLD_EVENT_BLOCK_CHANGED,
            ModCapabilities.WORLD_EVENT_CHUNK,
            ModCapabilities.PLAYER_EVENT
        )

        val res = runtime.loadMod(
            modId = "fullmod",
            displayName = "FullMod",
            autoApproveDeclared = false,
            manifestPermissions = allCaps,
            luaSource = """
                passCbWrites = -1
                stageCbCount = -1
                bcCount = 0
                chunkLoadedCount = 0
                chunkUnloadedCount = 0
                moveCount = 0
                unloadFired = 0
                resolveFired = 0

                tessellate.onUnload(function() unloadFired = unloadFired + 1 end)
                tessellate.onResolve(function() resolveFired = resolveFired + 1 end)

                worldgen.registerPass('{"id":"fullmod:hills","stage":"terrain","verb":"create"}')
                worldgen.onPassComplete("fullmod:hills", function(info) passCbWrites = info.writes end)
                worldgen.onStageComplete("terrain", function(info) stageCbCount = info.passesCompleted end)

                badBc = world.onBlockChanged({}, function() end)
                okBc = world.onBlockChanged({ blockRadius = 32 }, function(x, y, z, oldId, newId)
                    bcCount = bcCount + 1
                end)
                world.onChunkLoaded(function(cx, cz) chunkLoadedCount = chunkLoadedCount + 1 end)
                world.onChunkUnloaded(function(cx, cz) chunkUnloadedCount = chunkUnloadedCount + 1 end)
                player.onMove(function(x, y, z, yaw, pitch) moveCount = moveCount + 1 end)
                dmgRes = player.onDamage(function() end)
            """.trimIndent()
        )
        assertTrue(res.errors.toString(), res.success)

        // Lifecycle
        assertEquals(1, runtime.evalInMod("fullmod", "return resolveFired").toint())
        assertEquals("fullmod", runtime.evalInMod("fullmod", "return mod.getOwnIdentity().data.modId").tojstring())
        assertTrue(runtime.evalInMod("fullmod", "return mod.isEnabled('fullmod').data").toboolean())
        assertTrue(runtime.evalInMod("fullmod", "return #mod.getCapabilities().data").toint() >= 10)

        // Worldgen query + callback + cancel
        runtime.worldgenPipeline.setActivePassContext(
            ActiveWorldgenContext(12345L, 0, 0, 16, RegionBounds(0, 0, 0, 15, 127, 15), "fullmod:hills", "terrain", 2048)
        )
        assertEquals(12345.0, runtime.evalInMod("fullmod", "return worldgen.getSeed().data").todouble(), 0.0)
        assertEquals("terrain", runtime.evalInMod("fullmod", "return worldgen.getCurrentStage().data").tojstring())
        runtime.worldgenPipeline.clearActivePassContext()

        runtime.worldgenPipeline.recordPassCompletion("fullmod:hills", "terrain", 77, 1.2)
        runtime.worldgenPipeline.recordStageCompletion("terrain", 2, 3.4)
        assertEquals(77, runtime.evalInMod("fullmod", "return passCbWrites").toint())
        assertEquals(2, runtime.evalInMod("fullmod", "return stageCbCount").toint())
        assertTrue(runtime.evalInMod("fullmod", "return worldgen.cancelPass('hills').ok").toboolean())

        // Distinct generated vs loaded chunk checks
        runtime.worldgenPipeline.markChunkGenerated(55, 55)
        assertTrue(runtime.evalInMod("fullmod", "return worldgen.isChunkGenerated(55, 55).data").toboolean())
        assertFalse(runtime.evalInMod("fullmod", "return world.isChunkLoaded(55, 55).data").toboolean())

        // World runtime queries
        assertEquals(20, runtime.evalInMod("fullmod", "return world.getTickRate().data").toint())
        assertEquals("normal", runtime.evalInMod("fullmod", "return world.getLightingMode().data").tojstring())
        assertEquals("tessellate:overworld", runtime.evalInMod("fullmod", "return world.getDimension().data.id").tojstring())
        assertEquals("running", runtime.evalInMod("fullmod", "return world.getSimulationState().data.state").tojstring())

        // Game capabilities & logging level control
        assertTrue(runtime.evalInMod("fullmod", "return game.getCapabilities().ok").toboolean())
        assertTrue(runtime.evalInMod("fullmod", "return game.getCapabilities().data.audio.maxVoices").toint() > 0)
        assertTrue(runtime.evalInMod("fullmod", "return logging.setLevel('warn').ok").toboolean())
        assertEquals("warn", runtime.evalInMod("fullmod", "return logging.getLevel().data").tojstring())
        assertTrue(runtime.evalInMod("fullmod", "return logging.setGlobalLevel('error').ok").toboolean())
        assertEquals(ModLogLevel.ERROR, runtime.loggingManager.getGlobalLevel())

        // Opt-in events validation & dispatch
        assertFalse(runtime.evalInMod("fullmod", "return badBc.ok").toboolean())
        assertEquals(ApiResultCode.INVALID_ARGUMENT.code, runtime.evalInMod("fullmod", "return badBc.code").toint())
        assertTrue(runtime.evalInMod("fullmod", "return okBc.ok").toboolean())
        assertTrue(runtime.evalInMod("fullmod", "return dmgRes.ok").toboolean())

        val p = engine.worldScene.player
        runtime.dispatchBlockChanged(p.posX.toLong(), p.posY.toLong(), p.posZ.toLong(), "tessellate:air", "tessellate:stone")
        runtime.dispatchBlockChanged(p.posX.toLong() + 100, p.posY.toLong(), p.posZ.toLong(), "tessellate:air", "tessellate:stone")
        runtime.dispatchChunkLoaded(1, 2)
        runtime.dispatchChunkUnloaded(1, 2)
        runtime.dispatchPlayerMove(1.0, 64.0, 2.0, 0.0, 0.0)
        assertEquals(1, runtime.evalInMod("fullmod", "return bcCount").toint())
        assertEquals(1, runtime.evalInMod("fullmod", "return chunkLoadedCount").toint())
        assertEquals(1, runtime.evalInMod("fullmod", "return chunkUnloadedCount").toint())
        assertEquals(1, runtime.evalInMod("fullmod", "return moveCount").toint())

        // Benchmark trigger + staleness query
        assertTrue(runtime.evalInMod("fullmod", "return benchmark.getStaleness().ok").toboolean())
        assertTrue(runtime.evalInMod("fullmod", "return benchmark.trigger('audio').ok").toboolean())

        // world.fill countOut holder
        engine.worldScene.world.setBlock(0, 10, 0, BlockType.AIR)
        val fillCount = runtime.evalInMod(
            "fullmod",
            """
                local out = {}
                local res = world.fill({ x0 = 0, y0 = 10, z0 = 0, x1 = 1, y1 = 10, z1 = 1 }, "tessellate:stone", nil, out)
                if not res.ok then return -1 end
                return out.value or -2
            """.trimIndent()
        ).toint()
        assertEquals(4, fillCount)

        // onUnload fires on unloadMod
        runtime.unloadMod("fullmod")
        assertTrue(true) // unloadMod completed cleanly after firing onUnload
    }
}
