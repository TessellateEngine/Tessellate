package com.nitrous.tessellate

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.api.AddonCode
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModConsentStore
import com.nitrous.tessellate.modding.ModDependencyResolver
import com.nitrous.tessellate.modding.ModManifestPermissions
import com.nitrous.tessellate.modding.ModRegistry
import com.nitrous.tessellate.modding.ModScanner
import com.nitrous.tessellate.modding.ModStatus
import com.nitrous.tessellate.modding.PermissionsJsonParser
import com.nitrous.tessellate.modding.TargetedCapabilityGrant
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.ui.SlidingToastManager
import com.nitrous.tessellate.ui.SlidingToastOverlayController
import com.nitrous.tessellate.ui.ToastActionSpec
import com.nitrous.tessellate.ui.ToastIconSpec
import com.nitrous.tessellate.ui.ToastIconType
import com.nitrous.tessellate.ui.ToastKind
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
import java.io.File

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
