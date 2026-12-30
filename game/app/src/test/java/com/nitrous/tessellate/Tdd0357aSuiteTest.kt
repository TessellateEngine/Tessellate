package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.audio.NullAudioFramework
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.modding.CapabilityReach
import com.nitrous.tessellate.modding.ConsentTier
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModManifestPermissions
import com.nitrous.tessellate.modding.ModType
import com.nitrous.tessellate.modding.TargetedCapabilityGrant
import com.nitrous.tessellate.registry.ContentType
import com.nitrous.tessellate.settings.IslandGradientStyle
import com.nitrous.tessellate.settings.SettingImpact
import com.nitrous.tessellate.settings.SettingImpactJsonCodec
import com.nitrous.tessellate.settings.SettingsIslandLoader
import com.nitrous.tessellate.settings.SettingsIslandModel
import com.nitrous.tessellate.settings.SettingsIslandRegistry
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkPos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.Buffer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0357aSuiteTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newEngine(): TessellateEngine {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        return TessellateEngine(ctx, autoInitialize = false)
    }

    private fun perms(vararg caps: String, addonTargets: Set<String> = emptySet()): ModManifestPermissions {
        return ModManifestPermissions(
            capabilities = caps.toSet(),
            targetedGrants = addonTargets.map { TargetedCapabilityGrant(ModCapabilities.ADDON_INFO_READ, it) }
        )
    }

    @Test
    fun allElevenNewCapabilitiesAreRegisteredWithCorrectReachAndTier() {
        val expected = listOf(
            ModCapabilities.CONTENT_READ to (CapabilityReach.SELF to ConsentTier.NORMAL),
            ModCapabilities.CONTENT_EVENT to (CapabilityReach.SELF to ConsentTier.NORMAL),
            ModCapabilities.PLAYER_ATTRIBUTE_READ to (CapabilityReach.SELF to ConsentTier.NORMAL),
            ModCapabilities.GAME_DIAGNOSTICS_READ to (CapabilityReach.SELF to ConsentTier.NORMAL),
            ModCapabilities.WORLDGEN_LOD_INVALIDATE to (CapabilityReach.SELF to ConsentTier.NORMAL),
            ModCapabilities.WORLDGEN_EVENT to (CapabilityReach.SELF to ConsentTier.NORMAL),
            ModCapabilities.ADDON_INFO_READ to (CapabilityReach.ADDON to ConsentTier.NORMAL),
            ModCapabilities.SETTINGS_ISLAND_REGISTER to (CapabilityReach.SELF to ConsentTier.NORMAL),
            ModCapabilities.SETTINGS_ISLAND_READ to (CapabilityReach.SELF to ConsentTier.NORMAL),
            ModCapabilities.AUDIO_EVENT to (CapabilityReach.SELF to ConsentTier.NORMAL),
            ModCapabilities.ENGINE_DIAGNOSTICS_READ to (CapabilityReach.SELF to ConsentTier.ENGINE)
        )

        for ((cap, rt) in expected) {
            assertTrue("Missing known capability $cap", ModCapabilities.isKnownCapability(cap))
            assertEquals("Wrong reach for $cap", rt.first, ModCapabilities.reachFor(cap))
            assertEquals("Wrong tier for $cap", rt.second, ModCapabilities.describe(cap)?.tier)
        }
        assertTrue(ModCapabilities.isEngineCapability(ModCapabilities.ENGINE_DIAGNOSTICS_READ))
        assertFalse(ModCapabilities.isEngineCapability(ModCapabilities.GAME_DIAGNOSTICS_READ))
    }

    @Test
    fun contentTypeCoversAllTenEngineFamilies() {
        assertEquals(10, ContentType.entries.size)
        val expectedNames = setOf(
            "block", "item", "recipe", "entity", "sound",
            "attribute", "command", "structure", "worldgenPass", "settingsTab"
        )
        assertEquals(expectedNames, ContentType.entries.map { it.wireName }.toSet())
    }

    @Test
    fun contentGetReturnsIdentityAndGetInfoReturnsDescriptor() {
        val engine = newEngine()
        val rt = engine.luaModRuntime
        val res = rt.loadMod(
            modId = "content_tester",
            displayName = "Content Tester",
            autoApproveDeclared = false,
            manifestPermissions = perms(ModCapabilities.CONTENT_READ, ModCapabilities.CONTENT_EVENT),
            luaSource = """
                local g = content.get("tessellate:dirt", "block")
                assert(g.ok, "content.get failed")
                assert(g.data ~= nil, "expected dirt identity")
                assert(g.data.type == "block", "type mismatch")
                assert(g.data.hardness == nil, "content.get must return identity only")

                local info = content.getInfo("tessellate:dirt", "block")
                assert(info.ok, "content.getInfo failed")
                assert(info.data ~= nil, "expected dirt info")
                assert(info.data.hardness ~= nil, "content.getInfo must include hardness")

                local missing = content.get("tessellate:nope_12345", "block")
                assert(missing.ok and missing.data == nil, "missing content should be ok+nil")

                local listed = content.list("block")
                assert(listed.ok and #listed.data > 0, "content.list(block) should be non-empty")

                local allListed = content.list()
                assert(allListed.ok and #allListed.data >= #listed.data, "content.list() should include all families")

                local ev = content.onContentRegistered(function(entry) end)
                assert(ev.ok == true, "onContentRegistered should succeed")
            """.trimIndent()
        )
        assertTrue("Errors: ${res.errors}", res.success)
    }

    @Test
    fun playerAttributeInfoAndChangedEventWork() {
        val engine = newEngine()
        val rt = engine.luaModRuntime
        val res = rt.loadMod(
            modId = "attr_tester",
            displayName = "Attr Tester",
            autoApproveDeclared = false,
            manifestPermissions = perms(ModCapabilities.PLAYER_ATTRIBUTE_READ, ModCapabilities.PLAYER_EVENT),
            luaSource = """
                _G.attrEvents = 0
                local sub = player.onAttributeChanged("Tessellate:health", function(k, oldV, newV)
                    _G.attrEvents = _G.attrEvents + 1
                end)
                assert(sub.ok, "onAttributeChanged failed")
                local info = player.getAttributeInfo("Tessellate:health")
                assert(info.ok and info.data ~= nil, "getAttributeInfo failed")
                assert(info.data.base ~= nil and info.data.final ~= nil and info.data.modifiers ~= nil, "missing attribute fields")
            """.trimIndent()
        )
        assertTrue("Errors: ${res.errors}", res.success)
        engine.worldScene.player.attributes.setBaseValue("Tessellate:health", 24f)
        // Verify listener path stays wired and no crash occurs
        val info = engine.worldScene.player.attributes.getAttributeInfo("Tessellate:health")
        assertNotNull(info)
        assertEquals(24f, info.base, 0.001f)
    }

    @Test
    fun worldDistanceTierAndDimensionHonorSettings() {
        val engine = newEngine()
        val rt = engine.luaModRuntime

        // Disabled state returns -1 (value) or "Disabled" (enum)
        engine.updateAndPersistSettings { it.copy(distantViewEnabled = false, distanceTierReturnFormat = "value") }
        val rOffVal = rt.loadMod(
            modId = "dist_off_val",
            autoApproveDeclared = false,
            manifestPermissions = perms(ModCapabilities.WORLD_SIMULATION_READ),
            luaSource = """
                local d = world.getDistanceTier(0, 64, 0)
                assert(d.ok and d.data == -1, "expected -1 when DV off in value mode, got " .. tostring(d.data))
                local dim = world.getDimension()
                assert(dim.ok and dim.data.id ~= nil and dim.data.buildMin == -128 and dim.data.buildMax == 511, "bad dimension info")
            """.trimIndent()
        )
        assertTrue("Errors: ${rOffVal.errors}", rOffVal.success)

        engine.updateAndPersistSettings { it.copy(distantViewEnabled = false, distanceTierReturnFormat = "enum") }
        val rOffEnum = rt.loadMod(
            modId = "dist_off_enum",
            autoApproveDeclared = false,
            manifestPermissions = perms(ModCapabilities.WORLD_SIMULATION_READ),
            luaSource = """
                local d = world.getDistanceTier(0, 64, 0)
                assert(d.ok and d.data == "Disabled", "expected Disabled when DV off in enum mode, got " .. tostring(d.data))
            """.trimIndent()
        )
        assertTrue("Errors: ${rOffEnum.errors}", rOffEnum.success)

        engine.updateAndPersistSettings { it.copy(distantViewEnabled = true, distanceTierReturnFormat = "value") }
        val rOn = rt.loadMod(
            modId = "dist_on",
            autoApproveDeclared = false,
            manifestPermissions = perms(ModCapabilities.WORLD_SIMULATION_READ),
            luaSource = """
                local px, py, pz = 0, 64, 0
                local d = world.getDistanceTier(px, py, pz)
                assert(d.ok and type(d.data) == "number" and d.data >= 1, "expected numeric tier >= 1, got " .. tostring(d.data))
            """.trimIndent()
        )
        assertTrue("Errors: ${rOn.errors}", rOn.success)
    }

    @Test
    fun gameAndEngineDiagnosticsEnforceCapabilitiesAndEngineType() {
        val engine = newEngine()
        val rt = engine.luaModRuntime

        val rGame = rt.loadMod(
            modId = "diag_content",
            autoApproveDeclared = false,
            manifestPermissions = perms(ModCapabilities.GAME_DIAGNOSTICS_READ, ModCapabilities.ENGINE_DIAGNOSTICS_READ),
            modType = ModType.CONTENT,
            manifestTypeLocked = true,
            luaSource = """
                local g = game.getDiagnostics()
                assert(g.ok and g.data.memory ~= nil and g.data.thermal ~= nil and g.data.device ~= nil, "bad game diagnostics")
                assert(g.data.memory.onHeap ~= nil and g.data.memory.offHeap ~= nil and g.data.memory.pss ~= nil and g.data.memory.rss ~= nil, "missing mem fields")
                assert(g.data.device.gpu ~= nil, "missing gpu field")
                local e = engine.getDiagnostics()
                assert(not e.ok, "content mod MUST NOT call engine.getDiagnostics")
            """.trimIndent()
        )
        assertTrue("Errors: ${rGame.errors}", rGame.success)

        val rEngine = rt.loadMod(
            modId = "diag_engine",
            autoApproveDeclared = false,
            manifestPermissions = perms(ModCapabilities.ENGINE_DIAGNOSTICS_READ),
            modType = ModType.ENGINE,
            manifestTypeLocked = true,
            luaSource = """
                local e = engine.getDiagnostics()
                assert(e.ok and e.data ~= nil and e.data.tickCost ~= nil and e.data.subsystemMemory ~= nil, "engine mod should read engine.getDiagnostics")
            """.trimIndent()
        )
        assertTrue("Errors: ${rEngine.errors}", rEngine.success)
    }

    @Test
    fun modInfoWorldgenLodAudioAndAddonInfoApisWork() {
        val engine = newEngine()
        val rt = engine.luaModRuntime
        val targetRes = rt.loadMod(
            modId = "other_mod",
            autoApproveDeclared = false,
            manifestPermissions = perms(),
            luaSource = "-- target mod for addon.info.get"
        )
        assertTrue("Errors: ${targetRes.errors}", targetRes.success)

        val res = rt.loadMod(
            modId = "gap_api_mod",
            autoApproveDeclared = false,
            manifestPermissions = perms(
                ModCapabilities.MOD_SELF_READ,
                ModCapabilities.WORLDGEN_QUERY,
                ModCapabilities.WORLDGEN_LOD_INVALIDATE,
                ModCapabilities.WORLDGEN_EVENT,
                ModCapabilities.AUDIO_QUERY,
                ModCapabilities.AUDIO_EVENT,
                ModCapabilities.ADDON_INFO_READ,
                addonTargets = setOf("other_mod")
            ),
            luaSource = """
                local mi = mod.getInfo()
                assert(mi.ok and mi.data.id == "gap_api_mod" and mi.data.identity == mi.data.id, "mod.getInfo identity mismatch")
                assert(mi.data.capabilities ~= nil, "mod.getInfo missing capabilities")

                local rev = worldgen.getChunkRevision(0, 0)
                assert(rev.ok and type(rev.data) == "number", "worldgen.getChunkRevision failed")

                local invSub = worldgen.onLodInvalidated(function(cx, cz, r) end)
                assert(invSub.ok, "onLodInvalidated failed")

                local inv = worldgen.invalidateLod(0, 0)
                assert(inv.ok, "invalidateLod failed")

                local vt = audio.getVoiceTier()
                assert(vt.ok and type(vt.data) == "number", "audio.getVoiceTier failed")
                assert(audio.onVoiceTierChanged(function(e) end).ok, "onVoiceTierChanged failed")
                assert(audio.onAtcCull(function(e) end).ok, "onAtcCull failed")

                local ai = addon.info.get("other_mod")
                assert(ai.ok and ai.data.targetModId == "other_mod" and ai.data.hooks ~= nil and ai.data.addons ~= nil, "addon.info.get failed")
            """.trimIndent()
        )
        assertTrue("Errors: ${res.errors}", res.success)
    }

    @Test
    fun filesListAndDeleteHonorFilesystemAuthorizer() {
        val engine = newEngine()
        val rt = engine.luaModRuntime
        val modDir = File(engine.appContext.getExternalFilesDir(null) ?: engine.appContext.filesDir, "mods/fs_tester").apply {
            mkdirs()
        }
        val sample = File(modDir, "hello.txt").apply { writeText("hi") }

        val res = rt.loadMod(
            modId = "fs_tester",
            autoApproveDeclared = false,
            manifestPermissions = perms(ModCapabilities.FILES_IO),
            luaSource = """
                local listed = files.list(".")
                assert(listed.ok and #listed.data >= 1, "files.list failed")
                local del = files.delete("hello.txt")
                assert(del.ok, "files.delete failed")
            """.trimIndent()
        )
        assertTrue("Errors: ${res.errors}", res.success)
        assertFalse("Expected hello.txt to be deleted", sample.exists())
    }

    @Test
    fun vanillaSettingsJsonAndModIslandAndLuaParityWork() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val reg = SettingsIslandRegistry()
        SettingsIslandLoader.loadVanillaInto(ctx, reg)

        val vanilla = reg.getIsland("tessellate")
        assertNotNull("Vanilla island missing", vanilla)
        val orderedTabs = reg.getTabsForIsland("tessellate").map { it.id }
        assertEquals(
            listOf(
                "general", "graphics", "quality", "accessibility", "controls",
                "culling", "audio", "miscellaneous", "experiments", "debug"
            ),
            orderedTabs
        )

        // Check LOD Rot special description in quality.json
        val quality = reg.getTab("tessellate", "quality")
        assertNotNull(quality)
        val lodRot = quality!!.sections.flatMap { it.settings }.firstOrNull { it.id == "tessellate:lod_rot" }
        assertNotNull(lodRot)
        assertEquals("causes myopia", lodRot!!.description)

        // Impact codec supports stringified and object forms
        assertEquals(SettingImpact.Variable, SettingImpactJsonCodec.parse("varies"))
        assertEquals(SettingImpact.Range(2, 9), SettingImpactJsonCodec.parse("2,9"))
        assertEquals(SettingImpact.Range(4, 4), SettingImpactJsonCodec.parse("4"))
        assertEquals(SettingImpact.Range(1, 5), SettingImpactJsonCodec.parse(mapOf("min" to 1, "max" to 5)))

        // Mod island from <modDir>/jsons/settings/ with gradient, animation, and omitted tabOrder (read order)
        val modDir = tempFolder.newFolder("fancy_mod")
        val settingsDir = File(modDir, "jsons/settings").apply { mkdirs() }
        File(settingsDir, "settings_island.json").writeText(
            """
            {
              "id": "fancy_mod",
              "name": "Fancy Mod",
              "color": "#FF00AA",
              "color2": "#00EEFF",
              "gradientStyle": "diagonal",
              "animated": true
            }
            """.trimIndent()
        )
        File(settingsDir, "a_first.json").writeText(
            """
            {
              "id": "first_tab",
              "name": "First",
              "sections": [{
                "id": "sec1",
                "name": "Main",
                "settings": [{
                  "id": "fancy_mod:boost",
                  "name": "Boost",
                  "type": "slider",
                  "default": 2,
                  "min": 0,
                  "max": 10,
                  "step": 1,
                  "performanceImpact": { "min": 1, "max": 6 },
                  "memoryImpact": "0,2",
                  "thermalImpact": "varies"
                }]
              }]
            }
            """.trimIndent()
        )
        File(settingsDir, "b_second.json").writeText(
            """
            { "id": "second_tab", "name": "Second", "sections": [] }
            """.trimIndent()
        )
        assertTrue(SettingsIslandLoader.loadModIslandInto("fancy_mod", modDir, reg))
        val fancy = reg.getIsland("fancy_mod")
        assertNotNull(fancy)
        assertTrue(fancy!!.hasGradient)
        assertEquals(IslandGradientStyle.DIAGONAL, fancy.gradientStyle)
        assertTrue(fancy.animated)
        assertEquals(listOf("first_tab", "second_tab"), reg.getTabsForIsland("fancy_mod").map { it.id })

        // Lua settings.registerIsland / registerTab / getIsland parity
        val engine = newEngine()
        val luaRes = engine.luaModRuntime.loadMod(
            modId = "lua_island_mod",
            autoApproveDeclared = false,
            manifestPermissions = perms(
                ModCapabilities.SETTINGS_ISLAND_REGISTER,
                ModCapabilities.SETTINGS_ISLAND_READ
            ),
            luaSource = """
                local ok1 = settings.registerIsland({
                    id = "lua_island_mod",
                    name = "Lua Island",
                    color = "#112233",
                    color2 = "#445566",
                    gradientStyle = "radial",
                    animated = false
                })
                assert(ok1.ok, "registerIsland failed")
                local ok2 = settings.registerTab({
                    id = "lua_tab",
                    name = "Lua Tab",
                    island = "lua_island_mod",
                    sections = {
                        {
                            id = "lua_sec",
                            name = "Sec",
                            settings = {
                                {
                                    id = "lua_island_mod:flag",
                                    name = "Flag",
                                    type = "toggle",
                                    default = true,
                                    performanceImpact = "0,1",
                                    memoryImpact = "0",
                                    thermalImpact = "varies"
                                }
                            }
                        }
                    }
                })
                assert(ok2.ok, "registerTab failed")
                local got = settings.getIsland("lua_island_mod")
                assert(got.ok and got.data ~= nil and got.data.gradientStyle == "radial", "getIsland failed")
            """.trimIndent()
        )
        assertTrue("Errors: ${luaRes.errors}", luaRes.success)
        assertNull(reg.getIsland("does_not_exist"))
        assertEquals(SettingsIslandModel::class, engine.luaModRuntime.settingsIslandRegistry.getIsland("lua_island_mod")!!::class)
    }
}
