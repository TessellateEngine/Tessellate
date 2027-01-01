package com.nitrous.tessellate

import com.nitrous.tessellate.api.AddonCode
import com.nitrous.tessellate.api.ApiCodeCatalog
import com.nitrous.tessellate.api.ApiCodeDomain
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.BenchmarkCode
import com.nitrous.tessellate.api.ModQueryCode
import com.nitrous.tessellate.api.QueryResult
import com.nitrous.tessellate.audio.AudioBenchmarkController
import com.nitrous.tessellate.audio.AudioManager
import com.nitrous.tessellate.audio.BenchmarkMeasurementContext
import com.nitrous.tessellate.audio.BenchmarkScope
import com.nitrous.tessellate.audio.ConservativeAudioDefaults
import com.nitrous.tessellate.audio.NullAudioFramework
import com.nitrous.tessellate.modding.AddonManager
import com.nitrous.tessellate.modding.AddonNamespace
import com.nitrous.tessellate.modding.AddonVerb
import com.nitrous.tessellate.modding.CapabilityReach
import com.nitrous.tessellate.modding.ConsentTier
import com.nitrous.tessellate.modding.HookArgs
import com.nitrous.tessellate.modding.InterceptResult
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.TargetedCapabilityGrant
import com.nitrous.tessellate.registry.RegistryBootstrap
import com.nitrous.tessellate.settings.ui.SettingsStrikeThroughManager
import com.nitrous.tessellate.settings.ui.StrikeTargetType
import com.nitrous.tessellate.ui.SlidingToastManager
import com.nitrous.tessellate.ui.ToastIconSpec
import com.nitrous.tessellate.ui.ToastIconType
import com.nitrous.tessellate.ui.ToastKind
import com.nitrous.tessellate.world.FillCountOut
import com.nitrous.tessellate.world.FillRegion
import com.nitrous.tessellate.world.GameMode
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldFillService
import com.nitrous.tessellate.world.WorldSession
import com.nitrous.tessellate.world.WorldType
import com.nitrous.tessellate.worldgen.ActiveWorldgenContext
import com.nitrous.tessellate.worldgen.PassCompletePayload
import com.nitrous.tessellate.worldgen.PassOrderingConstraint
import com.nitrous.tessellate.worldgen.PassWriteFilters
import com.nitrous.tessellate.worldgen.RegionBounds
import com.nitrous.tessellate.worldgen.StageCompletePayload
import com.nitrous.tessellate.worldgen.StructureInfo
import com.nitrous.tessellate.worldgen.WorldgenPassSpec
import com.nitrous.tessellate.worldgen.WorldgenPipelineManager
import com.nitrous.tessellate.worldgen.WorldgenStage
import com.nitrous.tessellate.worldgen.WorldgenVerb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pure JVM tests for TDD-035.2 — Toasty Finalization, Addon Model & Reach x Tier.
 */
class Tdd0352CoreTest {

    @Test
    fun `reach x tier model separates disjoint scopes and reclassifies engine capabilities`() {
        // audio.atc.observe downgraded to Self/Normal
        val observe = ModCapabilities.describe(ModCapabilities.AUDIO_ATC_OBSERVE)
        assertEquals(CapabilityReach.SELF, observe.reach)
        assertEquals(ConsentTier.NORMAL, observe.tier)
        assertFalse(observe.isEnginePermission)
        assertFalse(ModCapabilities.isKnownCapability("engine.audio.atc.observe"))

        // Remaining engine.audio.* upgraded to Vanilla/ENGINE
        val engineCaps = listOf(
            ModCapabilities.ENGINE_AUDIO_ATC_CONFIGURE,
            ModCapabilities.ENGINE_AUDIO_ATC_OVERRIDE,
            ModCapabilities.ENGINE_AUDIO_VOICE_BUDGET_CONFIGURE,
            ModCapabilities.ENGINE_AUDIO_MIXER_CONFIGURE,
            ModCapabilities.ENGINE_AUDIO_MIXER_EXTENSION
        )
        for (cap in engineCaps) {
            val d = ModCapabilities.describe(cap)
            assertEquals("Expected VANILLA reach for $cap", CapabilityReach.VANILLA, d.reach)
            assertEquals("Expected ENGINE tier for $cap", ConsentTier.ENGINE, d.tier)
            assertTrue("Expected isEnginePermission for $cap", d.isEnginePermission)
            assertTrue("Engine tier must be session-only by default for $cap", ModCapabilities.requiresSessionOnlyConsent(setOf(cap)))
        }

        // ui.toast has lower UI tier rank than ui.alert
        val toastDesc = ModCapabilities.describe(ModCapabilities.UI_TOAST)
        val alertDesc = ModCapabilities.describe(ModCapabilities.UI_ALERT)
        assertEquals(CapabilityReach.SELF, toastDesc.reach)
        assertEquals(ConsentTier.NORMAL, toastDesc.tier)
        assertTrue(toastDesc.uiTierRank < alertDesc.uiTierRank)

        // Humiliation caps remain All Other
        assertEquals(CapabilityReach.ALL_OTHER, ModCapabilities.describe(ModCapabilities.AUDIO_CROSS_MOD_DISFIGURE).reach)
        assertEquals(CapabilityReach.ALL_OTHER, ModCapabilities.describe(ModCapabilities.AUDIO_CROSS_MOD_SEE).reach)

        // Addon 5x4 matrix + addon.settings.strikeThrough
        assertEquals(5, AddonNamespace.entries.size)
        assertEquals(4, AddonVerb.entries.size)
        for (ns in AddonNamespace.entries) {
            for (verb in AddonVerb.entries) {
                val cap = ModCapabilities.addonCapabilityFor(ns.wireName, verb.wireName)
                assertTrue("Expected known addon capability $cap", ModCapabilities.isKnownCapability(cap))
                val desc = ModCapabilities.describe(cap)
                assertEquals(CapabilityReach.ADDON, desc.reach)
                val expectedTier = if (verb == AddonVerb.INTERCEPT) ConsentTier.WARNING else ConsentTier.NORMAL
                assertEquals("Unexpected tier for $cap", expectedTier, desc.tier)
            }
        }
        val strikeDesc = ModCapabilities.describe(ModCapabilities.ADDON_SETTINGS_STRIKE_THROUGH)
        assertEquals(CapabilityReach.ADDON, strikeDesc.reach)
        assertEquals(ConsentTier.NORMAL, strikeDesc.tier)
    }

    @Test
    fun `target-bound consent hashes differ per targetModId`() {
        val grantA = TargetedCapabilityGrant(ModCapabilities.ADDON_CONTENT_ADD, targetModId = "mod_alpha")
        val grantB = TargetedCapabilityGrant(ModCapabilities.ADDON_CONTENT_ADD, targetModId = "mod_beta")
        val hashA = ModCapabilities.computeConsentHashForGrants(emptySet(), listOf(grantA))
        val hashB = ModCapabilities.computeConsentHashForGrants(emptySet(), listOf(grantB))
        assertNotEquals("Consent hash must bind targetModId", hashA, hashB)
        assertEquals(
            hashA,
            ModCapabilities.computeConsentHashForGrants(emptySet(), listOf(grantA.copy(targetModId = "MOD_ALPHA")))
        )
    }

    @Test
    fun `toasty supports priority overflow eviction, sticky, icons, model-pending, dismiss, and getQueue`() {
        var now = 1000L
        val manager = SlidingToastManager(maxQueueSize = 3, clockMs = { now })

        // Fill queue with 2 info + 1 recipe
        val (r1, h1) = manager.enqueueFromJson(
            """{"title":"Info 1","body":"First","category":"info"}""",
            ownerModId = "mod_a",
            hasToastCapability = { true }
        )
        assertTrue(r1.isOk && h1 != null)
        manager.enqueue("Info 2", "Second", kind = ToastKind.INFO, ownerModId = "mod_a")
        manager.enqueue("Recipe 1", "Unlocked", kind = ToastKind.RECIPE_UNLOCK, ownerModId = "mod_b")

        // Enqueueing a warning drops lowest-category oldest (Info 1)
        val warn = manager.enqueue("Warn!", "Check config", kind = ToastKind.WARNING, ownerModId = "mod_c")
        val qAfterWarn = (manager.getQueue() as QueryResult.Ok).value
        assertEquals(3, qAfterWarn.size)
        assertFalse(qAfterWarn.any { it.title == "Info 1" })
        assertTrue(qAfterWarn.any { it.handle == warn.handle })

        // Enqueueing an achievement drops Info 2 (lowest remaining)
        val ach = manager.enqueue(
            title = "Hero",
            body = "Did a thing",
            kind = ToastKind.ACHIEVEMENT,
            sticky = true,
            icon = ToastIconSpec(ToastIconType.MODEL, "mod_c:trophy_model"),
            ownerModId = "mod_c"
        )
        val qAfterAch = (manager.getQueue() as QueryResult.Ok).value
        assertFalse(qAfterAch.any { it.title == "Info 2" })
        assertTrue(qAfterAch.first { it.handle == ach.handle }.modelPending)
        assertTrue(qAfterAch.first { it.handle == ach.handle }.sticky)

        // Lower-priority incoming toast dropped when queue full of higher tiers
        manager.enqueue("Ignored Info", "Too low", kind = ToastKind.INFO, ownerModId = "mod_a")
        assertFalse((manager.getQueue() as QueryResult.Ok).value.any { it.title == "Ignored Info" })

        // Missing capability returns NO_PERMISSION
        val (denied, deniedHandle) = manager.enqueueFromJson(
            """{"title":"Nope","body":"Denied"}""",
            ownerModId = "mod_no_perm",
            hasToastCapability = { false }
        )
        assertEquals(ApiResultCode.NO_PERMISSION.code, denied.code)
        assertEquals(null, deniedHandle)

        // Sticky toast never auto-expires
        manager.dismiss(warn.handle)
        val active = manager.drainAndTick(now)
        assertEquals("Recipe 1", active?.title)
        now += 10_000L
        val stickyActive = manager.drainAndTick(now)
        assertEquals("Hero", stickyActive?.title)
        now += 600_000L
        assertEquals("Hero", manager.drainAndTick(now)?.title)

        // dismissAll clears active + pending
        assertTrue(manager.dismissAll().isOk)
        assertTrue((manager.getQueue() as QueryResult.Ok).value.isEmpty())
    }

    @Test
    fun `addon manager enforces declared hooks, typed HookArgs, target substitution, and lifecycle identity`() {
        val mgr = AddonManager()
        mgr.onModLoaded("host", "id:host-v1")
        mgr.onModLoaded("other_host", "id:other-v1")

        // Absent-target grant stays delayed unless force=true
        mgr.registerGrants(
            "addon_delayed",
            listOf(
                TargetedCapabilityGrant(ModCapabilities.ADDON_CONTENT_ADD, "future_mod", force = false),
                TargetedCapabilityGrant(ModCapabilities.ADDON_AUDIO_ADD, "future_mod", force = true)
            )
        )
        assertEquals(AddonCode.TARGET_NOT_LOADED.code, mgr.checkAddonGrant("addon_delayed", ModCapabilities.ADDON_CONTENT_ADD, "future_mod").code)
        assertTrue(mgr.checkAddonGrant("addon_delayed", ModCapabilities.ADDON_AUDIO_ADD, "future_mod").isOk)

        // Loading future_mod activates delayed grant and binds identity
        mgr.onModLoaded("future_mod", "id:future-v1")
        assertTrue(mgr.checkAddonGrant("addon_delayed", ModCapabilities.ADDON_CONTENT_ADD, "future_mod").isOk)

        // Unload deactivates; impostor with different stableIdentity does NOT inherit grant
        mgr.onModUnloaded("future_mod")
        assertEquals(AddonCode.TARGET_NOT_LOADED.code, mgr.checkAddonGrant("addon_delayed", ModCapabilities.ADDON_CONTENT_ADD, "future_mod").code)
        mgr.onModLoaded("future_mod", "id:impostor-v2")
        assertEquals(AddonCode.TARGET_GRANT_INACTIVE.code, mgr.checkAddonGrant("addon_delayed", ModCapabilities.ADDON_CONTENT_ADD, "future_mod").code)

        // Original identity reactivates
        mgr.onModUnloaded("future_mod")
        mgr.onModLoaded("future_mod", "id:future-v1")
        assertTrue(mgr.checkAddonGrant("addon_delayed", ModCapabilities.ADDON_CONTENT_ADD, "future_mod").isOk)

        // Target substitution prevention & ownership check
        mgr.registerGrants(
            "addon_a",
            listOf(
                TargetedCapabilityGrant(ModCapabilities.ADDON_CONTENT_INTERCEPT, "host"),
                TargetedCapabilityGrant(ModCapabilities.ADDON_SCRATCHPAD_REMOVE, "host")
            )
        )
        assertEquals(
            AddonCode.TARGET_MISMATCH.code,
            mgr.checkAddonGrant("addon_a", ModCapabilities.ADDON_CONTENT_INTERCEPT, "other_host").code
        )
        assertEquals(
            AddonCode.OWNER_MISMATCH.code,
            mgr.validateAddonResourceAccess("addon_a", ModCapabilities.ADDON_SCRATCHPAD_REMOVE, "host", "other_host").code
        )

        // Undeclared hook fails with HOOK_NOT_DECLARED (705)
        val undeclaredRes = mgr.registerInterceptor("addon_a", AddonNamespace.CONTENT, "host", "missing_hook") {
            InterceptResult.Observe(it)
        }
        assertEquals(AddonCode.HOOK_NOT_DECLARED.code, undeclaredRes.code)
        assertEquals(705, AddonCode.HOOK_NOT_DECLARED.code)

        // Declared hook fires with typed HookArgs and supports Modified / Cancel
        assertTrue(mgr.declareHook("host", AddonNamespace.CONTENT, "on_place").isOk)
        assertTrue(
            mgr.registerInterceptor("addon_a", AddonNamespace.CONTENT, "host", "on_place") { args ->
                val c = args as HookArgs.Content
                if (c.blockId == "tessellate:tnt") {
                    InterceptResult.Cancel
                } else {
                    InterceptResult.Modified(c.copy(blockId = "addon_a:glow_stone"))
                }
            }.isOk
        )
        val modOut = mgr.fireHook("host", AddonNamespace.CONTENT, "on_place", HookArgs.Content("tessellate:stone", 1, 2, 3))
        assertTrue(modOut is InterceptResult.Modified)
        assertEquals("addon_a:glow_stone", ((modOut as InterceptResult.Modified).args as HookArgs.Content).blockId)

        val cancelOut = mgr.fireHook("host", AddonNamespace.CONTENT, "on_place", HookArgs.Content("tessellate:tnt", 1, 2, 3))
        assertTrue(cancelOut is InterceptResult.Cancel)

        // Scratchpad single-key remove with optional value match; blank key forbidden
        val pad = mutableMapOf<String, Any?>("k1" to "v1", "k2" to "v2")
        assertFalse(
            mgr.removeScratchpadEntry("addon_a", "host", "", false, null, "host", { pad[it] }, { pad.remove(it) != null }).isOk
        )
        assertEquals(
            AddonCode.RESOURCE_NOT_FOUND.code,
            mgr.removeScratchpadEntry("addon_a", "host", "k1", true, "wrong", "host", { pad[it] }, { pad.remove(it) != null }).code
        )
        assertTrue(pad.containsKey("k1"))
        assertTrue(
            mgr.removeScratchpadEntry("addon_a", "host", "k1", true, "v1", "host", { pad[it] }, { pad.remove(it) != null }).isOk
        )
        assertFalse(pad.containsKey("k1"))
        assertTrue(pad.containsKey("k2"))

        // Ungated mod.isLoaded / getLoadedMods
        assertEquals(true, (mgr.isModLoaded("host") as QueryResult.Ok).value)
        assertEquals(false, (mgr.isModLoaded("nonexistent") as QueryResult.Ok).value)
        assertEquals(ModQueryCode.INVALID_MOD_ID.code, (mgr.isModLoaded("   ") as QueryResult.Err).code)
        assertTrue((mgr.getLoadedMods() as QueryResult.Ok).value.containsAll(listOf("host", "other_host", "future_mod")))
    }

    @Test
    fun `addon and mod query codes are globally registered in ApiCodeCatalog`() {
        for (entry in AddonCode.entries) {
            assertTrue("AddonCode ${entry.name} (${entry.code}) must be in catalog", ApiCodeCatalog.isKnownCode(entry.code))
            assertEquals(ApiCodeDomain.ADDON, ApiCodeCatalog.domainFor(entry.code))
        }
        for (entry in ModQueryCode.entries) {
            assertTrue("ModQueryCode ${entry.name} (${entry.code}) must be in catalog", ApiCodeCatalog.isKnownCode(entry.code))
            assertEquals(ApiCodeDomain.MOD_QUERY, ApiCodeCatalog.domainFor(entry.code))
        }
    }
}


// Consolidated suite (TDD-035.9 §7)

/**
 * Pure JVM unit tests for **TDD-035.3 — API Surface Completion & Gap Capabilities** core layer.
 */
class Tdd0353CoreTest {

    @Before
    fun setUp() {
        RegistryBootstrap.ensureInitialized()
    }

    @Test
    fun `all 16 TDD-035_3 capabilities are registered with correct Reach x Tier`() {
        val selfNormalCaps = listOf(
            ModCapabilities.SETTINGS_QUERY,
            ModCapabilities.SETTINGS_OWNER_READ,
            ModCapabilities.WORLDGEN_QUERY,
            ModCapabilities.WORLDGEN_CANCEL,
            ModCapabilities.WORLDGEN_HOOK_REGISTER,
            ModCapabilities.WORLD_SIMULATION_READ,
            ModCapabilities.MOD_SELF_READ,
            ModCapabilities.BENCHMARK_QUERY,
            ModCapabilities.BENCHMARK_CANCEL,
            ModCapabilities.GAME_CAPABILITIES_READ,
            ModCapabilities.LOGGING_LEVEL_READ,
            ModCapabilities.LOGGING_LEVEL_MODIFY,
            ModCapabilities.WORLD_EVENT_BLOCK_CHANGED,
            ModCapabilities.WORLD_EVENT_CHUNK,
            ModCapabilities.PLAYER_EVENT
        )
        assertEquals(15, selfNormalCaps.size)
        for (cap in selfNormalCaps) {
            assertTrue("Expected known capability: $cap", ModCapabilities.isKnownCapability(cap))
            assertEquals("Expected SELF reach for $cap", CapabilityReach.SELF, ModCapabilities.reachFor(cap))
            assertEquals("Expected NORMAL tier for $cap", ConsentTier.NORMAL, ModCapabilities.tierFor(cap))
            val desc = ModCapabilities.describe(cap)
            assertEquals(CapabilityReach.SELF, desc.reach)
            assertEquals(ConsentTier.NORMAL, desc.tier)
        }

        val allOtherCap = ModCapabilities.LOGGING_LEVEL_MODIFY_ALL
        assertTrue(ModCapabilities.isKnownCapability(allOtherCap))
        assertEquals(CapabilityReach.ALL_OTHER, ModCapabilities.reachFor(allOtherCap))
        assertEquals(ConsentTier.WARNING, ModCapabilities.tierFor(allOtherCap))
        val desc = ModCapabilities.describe(allOtherCap)
        assertEquals(CapabilityReach.ALL_OTHER, desc.reach)
        assertEquals(ConsentTier.WARNING, desc.tier)
    }

    @Test
    fun `SettingsStrikeThroughManager notifies listeners on apply and remove`() {
        val mgr = SettingsStrikeThroughManager()
        val events = mutableListOf<Triple<String, Boolean, String>>()
        mgr.addStrikeListener { targetType, targetId, struck, actorModId, _ ->
            events.add(Triple("${targetType.name}:$targetId", struck, actorModId))
        }

        val apply = mgr.applyStrike(
            actorModId = "alpha",
            stableIdentity = "id:alpha",
            targetType = StrikeTargetType.SETTING,
            targetId = "alpha:volume",
            targetOwnerModId = "alpha",
            reason = "locked",
            hasCapability = { it == ModCapabilities.SETTINGS_STRIKE_THROUGH }
        )
        assertTrue(apply.isOk)

        val remove = mgr.removeStrike("id:alpha", StrikeTargetType.SETTING, "alpha:volume")
        assertTrue(remove.isOk)

        assertEquals(
            listOf(
                Triple("SETTING:alpha:volume", true, "alpha"),
                Triple("SETTING:alpha:volume", false, "alpha")
            ),
            events
        )
    }

    @Test
    fun `WorldFillService writes actual changed block count into FillCountOut`() {
        val world = World(
            session = WorldSession(name = "Fill", gamemode = GameMode.CREATIVE, worldType = WorldType.FLAT, seed = 42L),
            deferTerrainGeneration = true
        )
        try {
            world.setBlock(0, 10, 0, com.nitrous.tessellate.world.BlockType.STONE)
            val region = FillRegion(0, 10, 0, 3, 10, 0) // 4 blocks total, 1 already stone
            val out = FillCountOut(value = -1)
            val res = WorldFillService.fill(
                world = world,
                region = region,
                blockId = "tessellate:stone",
                countOut = out
            )
            assertTrue(res.isOk)
            assertEquals(3, out.value)

            // Re-running identical fill changes 0 blocks
            val res2 = WorldFillService.fill(
                world = world,
                region = region,
                blockId = "tessellate:stone",
                countOut = out
            )
            assertTrue(res2.isOk)
            assertEquals(0, out.value)
        } finally {
            world.destroy()
        }
    }

    @Test
    fun `WorldgenPipelineManager supports TDD-035_3 queries, cancel, structures, regions, and callbacks`() {
        val mgr = WorldgenPipelineManager()
        val passEvents = mutableListOf<PassCompletePayload>()
        val stageEvents = mutableListOf<StageCompletePayload>()

        val spec = WorldgenPassSpec(
            fullId = "terra:ridges",
            localId = "ridges",
            ownerModId = "terra",
            stage = WorldgenStage.TERRAIN,
            verb = WorldgenVerb.CREATE,
            ordering = PassOrderingConstraint(before = listOf("terra:caves"), after = emptyList()),
            filters = PassWriteFilters()
        )
        assertTrue(mgr.registerPassSpec(spec).isOk)
        assertTrue(mgr.onPassComplete("terra:ridges") { passEvents.add(it) }.isOk)
        assertTrue(mgr.onStageComplete("terrain") { stageEvents.add(it) }.isOk)

        val ctx = ActiveWorldgenContext(
            seed = 987654321L,
            cx = 2,
            cz = -3,
            chunkSize = 16,
            bounds = RegionBounds(32, 0, -48, 47, 127, -33),
            currentPassId = "terra:ridges",
            currentStage = "terrain",
            budgetRemaining = 4096
        )
        mgr.setActivePassContext(ctx)
        assertEquals(987654321L, (mgr.getSeed() as QueryResult.Ok).value)
        assertEquals(2, (mgr.getChunkCoords() as QueryResult.Ok).value.cx)
        assertEquals(-3, (mgr.getChunkCoords() as QueryResult.Ok).value.cz)
        assertEquals(16, (mgr.getChunkSize() as QueryResult.Ok).value)
        assertEquals(47, (mgr.getChunkBounds() as QueryResult.Ok).value.maxX)
        assertEquals("terra:ridges", (mgr.getCurrentPass() as QueryResult.Ok).value)
        assertEquals("terrain", (mgr.getCurrentStage() as QueryResult.Ok).value)
        assertEquals(4096, (mgr.getBudgetRemaining() as QueryResult.Ok).value)
        assertTrue((mgr.getStageList() as QueryResult.Ok).value.contains("terrain"))
        assertEquals(listOf("terra:ridges"), (mgr.getPassesForStage("terrain") as QueryResult.Ok).value)
        mgr.clearActivePassContext()

        // Completion callbacks & write counts
        mgr.recordPassCompletion("terra:ridges", "terrain", 123, 4.5)
        mgr.recordStageCompletion("terrain", 1, 5.2)
        assertEquals(123, (mgr.getPassWriteCount("terra:ridges") as QueryResult.Ok).value)
        assertEquals(1, passEvents.size)
        assertEquals(123, passEvents[0].writes)
        assertEquals(1, stageEvents.size)

        // Ordering removal & cancellation
        assertEquals(
            ApiResultCode.NO_PERMISSION.code,
            mgr.cancelPass("terra", "ridges", hasCancelCap = { false }, hasCrossModCap = { false }).code
        )
        assertTrue(mgr.cancelPass("terra", "ridges", hasCancelCap = { true }, hasCrossModCap = { false }).isOk)
        assertTrue(mgr.isPassCancelled("terra:ridges"))
        assertTrue(mgr.removeOrdering("terra", "ridges", hasCrossModCap = { false }).isOk)
        val meta = (mgr.getPassMetadata("terra:ridges") as QueryResult.Ok).value
        assertTrue(meta.cancelled)
        assertTrue(meta.before.isEmpty())

        // Structures & generated regions
        val bounds = RegionBounds(10, 60, 10, 20, 75, 20)
        mgr.registerStructure(StructureInfo("vanilla:tower", "tower", bounds))
        assertTrue((mgr.isStructureBlock(15, 65, 15) as QueryResult.Ok).value)
        assertFalse((mgr.isStructureBlock(0, 65, 0) as QueryResult.Ok).value)
        assertNotNull((mgr.getStructureAt(15, 65, 15) as QueryResult.Ok).value)
        assertNull((mgr.getStructureAt(0, 65, 0) as QueryResult.Ok).value)
        assertEquals(bounds, (mgr.getStructureBounds("vanilla:tower") as QueryResult.Ok).value)

        mgr.recordGeneratedRegion(0, 0, 2, 1)
        assertTrue((mgr.isChunkGenerated(1, 1) as QueryResult.Ok).value)
        assertFalse((mgr.isChunkGenerated(9, 9) as QueryResult.Ok).value)
        assertEquals(1, (mgr.getGeneratedRegions() as QueryResult.Ok).value.size)
    }

    @Test
    fun `AudioBenchmarkController supports getLastResult, getStaleness, and cancelRunningResult`() {
        val am = AudioManager(NullAudioFramework()).also { it.start() }
        var currentContext = BenchmarkMeasurementContext(
            capturedAtEpochMs = 1_000L,
            deviceModel = "TestPhone",
            appVersion = "1.0.0",
            cpuFeatures = "neon"
        )
        try {
            val ctrl = AudioBenchmarkController(
                audioManager = am,
                workloadRunner = {
                    ConservativeAudioDefaults.asProposal(
                        advertisedMaxVoices = 64,
                        scope = BenchmarkScope.EVERYTHING,
                        context = currentContext
                    )
                },
                contextProvider = { currentContext }
            )

            // Before any run: unavailable result, stale=true with hasResult=false
            assertEquals(BenchmarkCode.UNAVAILABLE.code, ctrl.getLastResult().let { (it as QueryResult.Err).code })
            val beforeStale = (ctrl.getStaleness() as QueryResult.Ok).value
            assertTrue(beforeStale.isStale)
            assertFalse(beforeStale.hasResult)
            assertEquals(BenchmarkCode.UNAVAILABLE.code, ctrl.cancelRunningResult().code)

            ctrl.requestRecalibration(inWorld = false, scope = BenchmarkScope.EVERYTHING)
            assertTrue(ctrl.proceedWithConsent(runOnBackgroundThread = false).isOk)

            val last = (ctrl.getLastResult() as QueryResult.Ok).value
            assertEquals(BenchmarkScope.EVERYTHING, last.scope)

            val fresh = (ctrl.getStaleness() as QueryResult.Ok).value
            assertFalse(fresh.isStale)
            assertTrue(fresh.hasResult)

            currentContext = currentContext.copy(appVersion = "2.0.0")
            val staleNow = (ctrl.getStaleness() as QueryResult.Ok).value
            assertTrue(staleNow.isStale)
            assertTrue(staleNow.hasResult)
        } finally {
            am.release()
        }
    }
}
