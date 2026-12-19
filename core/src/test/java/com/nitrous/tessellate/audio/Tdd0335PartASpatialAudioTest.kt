// Total tests in this file: 11
package com.nitrous.tessellate.audio

import com.nitrous.tessellate.math.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.math.abs

/**
 * Pure JVM verification suite for TDD-033.5 Part A — Spatial Perception Layer:
 * - A1: SpatialAudioSystem (distance attenuation, stereo panning, reverb zones, tickwise update, separated values)
 * - A2: OcclusionSystem (4-bit packed cache, shape/stair-hole/rotation, incremental & periodic 5-30 tick updates)
 * - A3: AtcSystem (formula, hysteresis, culled voices kept registered, non-refcounted disable, engine floor)
 */
class Tdd0335PartASpatialAudioTest {

    // =========================================================================
    // A1 — SpatialAudioSystem
    // =========================================================================

    @Test
    fun `distance attenuation curve matches inverse-square default and supports linear and exponential models`() {
        val spatial = SpatialAudioSystem()
        assertEquals(AttenuationModel.INVERSE_SQUARE, spatial.attenuationConfig.model)

        // Within reference distance (1.0m) -> full gain
        assertEquals(1.0f, spatial.computeDistanceAttenuation(0.0f), 1e-4f)
        assertEquals(1.0f, spatial.computeDistanceAttenuation(1.0f), 1e-4f)

        // Inverse-square falls off monotonically with distance: 1 / (1 + (d - 1)^2)
        val at3 = spatial.computeDistanceAttenuation(3.0f)
        val at6 = spatial.computeDistanceAttenuation(6.0f)
        val at11 = spatial.computeDistanceAttenuation(11.0f)
        assertEquals(1.0f / 5.0f, at3, 1e-4f)
        assertEquals(1.0f / 26.0f, at6, 1e-4f)
        assertEquals(1.0f / 101.0f, at11, 1e-4f)
        assertTrue(at3 > at6 && at6 > at11)

        // Linear model reaches 0 at maxDistance
        spatial.attenuationConfig = AttenuationConfig(
            model = AttenuationModel.LINEAR,
            referenceDistance = 2.0f,
            rolloffFactor = 1.0f,
            defaultMaxDistance = 12.0f
        )
        assertEquals(1.0f, spatial.computeDistanceAttenuation(1.5f), 1e-4f)
        assertEquals(0.5f, spatial.computeDistanceAttenuation(7.0f), 1e-4f)
        assertEquals(0.0f, spatial.computeDistanceAttenuation(12.0f), 1e-4f)

        // Exponential model decays smoothly and remains positive
        spatial.attenuationConfig = AttenuationConfig(
            model = AttenuationModel.EXPONENTIAL,
            referenceDistance = 1.0f,
            rolloffFactor = 1.0f
        )
        val exp2 = spatial.computeDistanceAttenuation(2.0f)
        val exp4 = spatial.computeDistanceAttenuation(4.0f)
        assertEquals(Math.exp(-1.0).toFloat(), exp2, 1e-4f)
        assertEquals(Math.exp(-3.0).toFloat(), exp4, 1e-4f)
        assertTrue(exp2 > exp4 && exp4 > 0.0f)
    }

    @Test
    fun `stereo panning maps left center right via dot product with camera right vector`() {
        val spatial = SpatialAudioSystem()
        val listener = SpatialListenerState.fromPositionAndForward(
            position = Vec3(0.0, 0.0, 0.0),
            forward = Vec3(0.0, 0.0, -1.0) // facing -Z -> right is +X
        )
        spatial.updateListener(listener)

        assertEquals(-1.0f, spatial.computeStereoPan(listener.position, listener.right, Vec3(-10.0, 0.0, 0.0)), 1e-4f)
        assertEquals(0.0f, spatial.computeStereoPan(listener.position, listener.right, Vec3(0.0, 0.0, -10.0)), 1e-4f)
        assertEquals(1.0f, spatial.computeStereoPan(listener.position, listener.right, Vec3(10.0, 0.0, 0.0)), 1e-4f)
        assertEquals(0.0f, spatial.computeStereoPan(listener.position, listener.right, null), 1e-4f)

        // Turn camera to face +X -> right is now +Z
        val turned = SpatialListenerState.fromPositionAndForward(
            position = Vec3(0.0, 0.0, 0.0),
            forward = Vec3(1.0, 0.0, 0.0)
        )
        assertEquals(1.0f, spatial.computeStereoPan(turned.position, turned.right, Vec3(0.0, 0.0, 10.0)), 1e-4f)
        assertEquals(-1.0f, spatial.computeStereoPan(turned.position, turned.right, Vec3(0.0, 0.0, -10.0)), 1e-4f)
    }

    @Test
    fun `audio mixer applies equal-power stereo panning and separates boost from vOriginal`() {
        val vm = VoiceManager()
        val pool = AudioBufferPool(slotCount = 4, maxFramesPerBuffer = 256, channels = 2)
        val freeQ = AudioBufferQueue(4)
        val readyQ = AudioBufferQueue(4)
        pool.seedFreeQueue(freeQ)
        val occlusion = OcclusionSystem()
        val spatial = SpatialAudioSystem(occlusionSystem = occlusion)
        val atc = AtcSystem()
        val mixer = AudioMixer(vm, pool, freeQ, readyQ, spatial, atc)

        spatial.updateListener(
            SpatialListenerState.fromPositionAndForward(Vec3(0.0, 0.0, 0.0), Vec3(0.0, 0.0, -1.0))
        )

        val clip = WavSoundDecoder.generateSine(440.0, 0.25, 48000)
        val handle = vm.spawnVoice(
            event = SoundEvent("t:right", "sine.wav", Vec3(1.0, 0.0, 0.0), 0.5f, 1.0f, true, SoundCategory.SFX),
            ownerModId = "m1",
            clip = clip
        )
        val voice = vm.getVoice(handle.id)!!
        voice.boost = 1.5f
        voice.sampleRateTier = 2

        val slotIdx = mixer.mixNextBlock(48000, 128)
        assertTrue(slotIdx >= 0)
        val data = pool.slot(slotIdx).data

        var sumAbsL = 0.0f
        var sumAbsR = 0.0f
        for (f in 0 until 128) {
            sumAbsL += abs(data[f * 2])
            sumAbsR += abs(data[f * 2 + 1])
        }
        assertTrue("Hard right source should energize right channel", sumAbsR > 1.0f)
        assertTrue("Hard right source should be near silent on left channel", sumAbsL < 0.01f)

        // Verify strict separation of vOriginal, vEffective, boost, and Part C adaptive sampleRateTier
        assertEquals(0.5f, voice.volume, 1e-4f)
        assertEquals(0.5f, voice.vEffective, 1e-4f)
        assertEquals(1.5f, voice.boost, 1e-4f)
        assertEquals(0, voice.sampleRateTier)
        assertEquals(SampleRateTier.TIER_48K, voice.activeSampleRateTier)
    }

    @Test
    fun `reverb zone classification detects cave indoor room and open sky with chunk caching and invalidation`() {
        var probeCalls = 0
        var activeSample = ReverbGeometrySample(
            roofCoverage = 1.0f,
            wallCoverage = 1.0f,
            skyExposure = 0.0f,
            isNaturalTerrain = true
        )
        val spatial = SpatialAudioSystem(
            reverbGeometryProbe = ReverbGeometryProbe { _, _, _ ->
                probeCalls++
                activeSample
            }
        )

        // First call computes & caches ENCLOSED_CAVE
        assertEquals(ReverbZone.ENCLOSED_CAVE, spatial.getOrComputeReverbZone(1, 2, 3))
        assertEquals(ReverbZone.ENCLOSED_CAVE, spatial.getOrComputeReverbZone(1, 2, 3))
        assertEquals(1, probeCalls)
        assertEquals(1, spatial.getCachedReverbChunkCount())

        // Block change invalidates affected chunk (16, 32, 48 -> chunk 1, 2, 3)
        activeSample = ReverbGeometrySample(
            roofCoverage = 0.9f,
            wallCoverage = 0.6f,
            skyExposure = 0.5f,
            isNaturalTerrain = false
        )
        spatial.onBlockChanged(16, 32, 48)
        assertEquals(ReverbZone.INDOOR_ROOM, spatial.getOrComputeReverbZone(1, 2, 3))
        assertEquals(2, probeCalls)

        // Chunk change invalidates all vertical slices in (chunkX, chunkZ)
        activeSample = ReverbGeometrySample(
            roofCoverage = 0.1f,
            wallCoverage = 0.1f,
            skyExposure = 1.0f,
            isNaturalTerrain = false
        )
        spatial.onChunkChanged(1, 3)
        assertEquals(ReverbZone.OPEN_SKY, spatial.getOrComputeReverbZone(1, 2, 3))
        assertEquals(3, probeCalls)

        // World geometry change clears entire reverb cache
        spatial.onWorldGeometryChanged()
        assertEquals(0, spatial.getCachedReverbChunkCount())
    }

    @Test
    fun `listener movement updates spatial state tickwise without full-grid occlusion rebuild`() {
        val occlusion = OcclusionSystem(OcclusionConfig(gridSize = 32, recomputeIntervalTicks = 10))
        val spatial = SpatialAudioSystem(occlusionSystem = occlusion)
        val vm = VoiceManager()
        val clip = WavSoundDecoder.generateSine(440.0, 0.25, 48000)
        vm.spawnVoice(
            event = SoundEvent("t:s", "s.wav", Vec3(5.0, 64.0, 0.0), 0.8f, 1.0f, true, SoundCategory.SFX),
            ownerModId = "m1",
            clip = clip
        )

        spatial.updateListener(
            SpatialListenerState.fromPositionAndForward(Vec3(0.0, 64.0, 0.0), Vec3(0.0, 0.0, -1.0))
        )
        assertTrue(spatial.spatialCacheDirty)
        assertTrue(occlusion.isCacheOriginDirty())
        assertEquals(0L, occlusion.fullGridRecomputeOnListenerMoveCount)

        // Tickwise recompute clears spatial dirty flag and updates voice perception
        spatial.recomputeTickwise(vm.getActiveVoicesRaw())
        assertFalse(spatial.spatialCacheDirty)
        assertEquals(1L, spatial.tickRecomputeCount)
        val v = vm.getActiveVoicesRaw().first()
        assertEquals(1.0f, v.stereoPan, 1e-3f)
        assertTrue(v.vEffective < v.volume)

        // Multiple listener moves never trigger a full-grid occlusion rebuild
        for (x in 1..15) {
            spatial.updateListener(
                SpatialListenerState.fromPositionAndForward(Vec3(x.toDouble(), 64.0, 0.0), Vec3(0.0, 0.0, -1.0))
            )
            assertTrue(spatial.spatialCacheDirty)
        }
        assertEquals(0L, occlusion.fullGridRecomputeOnListenerMoveCount)
    }

    // =========================================================================
    // A2 — OcclusionSystem
    // =========================================================================

    @Test
    fun `occlusion cache quantizes 4-bit nibbles packed two per byte`() {
        val occlusion = OcclusionSystem(OcclusionConfig(gridSize = 16))
        // 16 x 16 = 256 cells -> packed 4-bit = 128 bytes exactly
        assertEquals(128, occlusion.getPackedByteCount())

        assertEquals(0, OcclusionSystem.quantizeTo4Bit(0.0f))
        assertEquals(15, OcclusionSystem.quantizeTo4Bit(1.0f))
        assertEquals(8, OcclusionSystem.quantizeTo4Bit(0.5f))
        assertEquals(0.0f, OcclusionSystem.dequantize4Bit(0), 1e-5f)
        assertEquals(1.0f, OcclusionSystem.dequantize4Bit(15), 1e-5f)

        // Store adjacent even and odd cells and ensure nibbles do not overwrite each other
        occlusion.onListenerMoved(Vec3(0.0, 64.0, 0.0))
        assertTrue(occlusion.setCellRaw(0, 0, 3))
        assertTrue(occlusion.setCellRaw(1, 0, 14))
        assertTrue(occlusion.setCellRaw(-1, 0, 7))
        assertEquals(3, occlusion.getCellRaw(0, 0))
        assertEquals(14, occlusion.getCellRaw(1, 0))
        assertEquals(7, occlusion.getCellRaw(-1, 0))
        assertEquals(14.0f / 15.0f, occlusion.getCellOcclusion(1, 0), 1e-4f)
    }

    @Test
    fun `shape aware occlusion evaluates full slab stairs hole and rotation`() {
        assertEquals(1.0f, BlockShapeDescriptor.FULL.computeDirectionalOcclusion(), 1e-4f)
        assertEquals(0.5f, BlockShapeDescriptor.SLAB.computeDirectionalOcclusion(), 1e-4f)
        assertEquals(0.75f, BlockShapeDescriptor.STAIRS.baseOcclusion, 1e-4f)

        // Stair facing North (rot=0): open upper quadrant at z < 0.5
        val stairNorth = BlockShapeDescriptor(BlockShapeKind.STAIRS, rotationQuarterTurns = 0)
        assertEquals(0.0f, stairNorth.sampleLocalOcclusion(0.5f, 0.75f, 0.2f), 1e-4f) // hole
        assertEquals(1.0f, stairNorth.sampleLocalOcclusion(0.5f, 0.75f, 0.8f), 1e-4f) // solid back
        assertEquals(1.0f, stairNorth.sampleLocalOcclusion(0.5f, 0.25f, 0.2f), 1e-4f) // solid base

        // Rotate stair East (rot=1): open upper quadrant moves to x >= 0.5
        val stairEast = BlockShapeDescriptor(BlockShapeKind.STAIRS, rotationQuarterTurns = 1)
        assertEquals(0.0f, stairEast.sampleLocalOcclusion(0.8f, 0.75f, 0.5f), 1e-4f)
        assertEquals(1.0f, stairEast.sampleLocalOcclusion(0.2f, 0.75f, 0.5f), 1e-4f)

        // Ray passing through the stair hole experiences strictly lower occlusion than solid wall
        val occThroughHole = stairNorth.computeDirectionalOcclusion(
            entryX = 0.5f, entryY = 0.75f, entryZ = 0.2f,
            dirX = 0.0f, dirY = 0.0f, dirZ = -1.0f
        )
        val occThroughSolid = stairNorth.computeDirectionalOcclusion(
            entryX = 0.5f, entryY = 0.25f, entryZ = 0.8f,
            dirX = 0.0f, dirY = 0.0f, dirZ = 1.0f
        )
        assertTrue(
            "Expected hole occlusion ($occThroughHole) < solid stair occlusion ($occThroughSolid)",
            occThroughHole < occThroughSolid
        )
        assertTrue(occThroughSolid < 1.0f)

        // Rotation changes directional attenuation between East and West holes
        val occEastWithNorthHole = stairNorth.computeDirectionalOcclusion(0.8f, 0.75f, 0.5f, 1.0f, 0.0f, 0.0f)
        val occEastWithEastHole = stairEast.computeDirectionalOcclusion(0.8f, 0.75f, 0.5f, 1.0f, 0.0f, 0.0f)
        assertTrue(occEastWithEastHole < occEastWithNorthHole)
    }

    @Test
    fun `occlusion system handles incremental source recompute periodic tickwise cadence and geometry invalidation`() {
        val blocks = mutableMapOf<Triple<Int, Int, Int>, BlockShapeDescriptor>()
        val occlusion = OcclusionSystem(
            initialConfig = OcclusionConfig(gridSize = 16, recomputeIntervalTicks = 10),
            blockShapeResolver = BlockShapeResolver { wx, wy, wz ->
                blocks[Triple(wx, wy, wz)] ?: BlockShapeDescriptor.AIR
            }
        )

        val listenerPos = Vec3(0.0, 64.0, 0.0)
        occlusion.onListenerMoved(listenerPos)
        blocks[Triple(3, 64, 0)] = BlockShapeDescriptor.FULL

        // Incremental recompute around moving source updates cells immediately
        val updatedCount = occlusion.recomputeAroundSource(Vec3(3.0, 64.0, 0.0), radiusCells = 1)
        assertTrue(updatedCount > 0)
        assertEquals(1L, occlusion.incrementalRecomputeCount)
        assertTrue(occlusion.getCellOcclusion(3, 0) > 0.0f)

        // Line of sight through a full block is strongly attenuated compared to unobstructed air
        val occAttenBlocked = occlusion.computeOcclusionAttenuation(listenerPos, Vec3(6.0, 64.0, 0.0))
        val occAttenOpen = occlusion.computeOcclusionAttenuation(listenerPos, Vec3(0.0, 64.0, -6.0))
        assertTrue("Blocked ray ($occAttenBlocked) must be lower than open ray ($occAttenOpen)", occAttenBlocked < occAttenOpen)

        // Periodic recompute clamps interval to [5, 30] and runs on tick 10 by default
        occlusion.onBlockChanged(3, 64, 0)
        assertTrue(occlusion.getDirtyCellCount() > 0)
        var ranAtTick = -1
        for (tick in 1..10) {
            if (occlusion.onTick(listenerPos)) {
                ranAtTick = tick
            }
        }
        assertEquals(10, ranAtTick)
        assertEquals(1L, occlusion.periodicRecomputeCount)
        assertEquals(0, occlusion.getDirtyCellCount())

        // Verify interval clamp bounds (2 -> 5, 99 -> 30)
        occlusion.updateConfig(OcclusionConfig(gridSize = 16, recomputeIntervalTicks = 2))
        assertEquals(5, occlusion.config.clampedRecomputeIntervalTicks)
        occlusion.updateConfig(OcclusionConfig(gridSize = 16, recomputeIntervalTicks = 99))
        assertEquals(30, occlusion.config.clampedRecomputeIntervalTicks)

        // Chunk and world invalidation mark cells dirty
        occlusion.onChunkChanged(0, 0)
        assertTrue(occlusion.getDirtyCellCount() > 0)
        occlusion.onWorldGeometryChanged()
        assertEquals(16 * 16, occlusion.getDirtyCellCount())
    }

    // =========================================================================
    // A3 — AtcSystem
    // =========================================================================

    @Test
    fun `atc formula enforces cull restore hysteresis and keeps culled voices registered in mixer`() {
        val vm = VoiceManager()
        val pool = AudioBufferPool(slotCount = 4, maxFramesPerBuffer = 256, channels = 2)
        val freeQ = AudioBufferQueue(4)
        val readyQ = AudioBufferQueue(4)
        pool.seedFreeQueue(freeQ)
        val spatial = SpatialAudioSystem()
        val atc = AtcSystem()
        val mixer = AudioMixer(vm, pool, freeQ, readyQ, spatial, atc)

        assertEquals(0.24f, AtcSystem.computeEffectiveVolume(0.8f, 0.5f, 0.6f), 1e-4f)

        val clip = WavSoundDecoder.generateSine(440.0, 0.25, 48000)
        val handle = vm.spawnVoice(
            event = SoundEvent("t:hyst", "s.wav", null, 1.0f, 1.0f, true, SoundCategory.SFX),
            ownerModId = "m1",
            clip = clip
        )
        val voice = vm.getVoice(handle.id)!!

        // At 0.025 (inside [0.02, 0.03]) starting unculled -> stays unculled
        voice.vEffective = 0.025f
        assertFalse(atc.evaluateVoice(voice))

        // Drop below 0.02 -> culled
        voice.vEffective = 0.015f
        assertTrue(atc.evaluateVoice(voice))

        // Rise to 0.025 (inside hysteresis band) -> stays culled
        voice.vEffective = 0.025f
        assertTrue(atc.evaluateVoice(voice))

        // Rise strictly above 0.03 -> restored
        voice.vEffective = 0.035f
        assertFalse(atc.evaluateVoice(voice))

        // Verify mixer skips synthesis for culled voice while keeping it registered in VoiceManager
        voice.position = Vec3(50.0, 0.0, 0.0) // inverse square -> well below 2%
        val slotIdx = mixer.mixNextBlock(48000, 128)
        assertTrue(slotIdx >= 0)
        assertTrue("Culled voice must remain registered", vm.isPlaying(handle.id))
        assertTrue(voice.isCulledByAtc)
        assertEquals(1L, mixer.getAtcCulledSkipCount())
        assertTrue("Culled block should contain silence", pool.slot(slotIdx).data.all { it == 0.0f })

        // Move voice close again -> automatically restored and audible
        voice.position = Vec3(1.0, 0.0, 0.0)
        val slot2 = mixer.mixNextBlock(48000, 128)
        assertFalse(voice.isCulledByAtc)
        assertTrue(pool.slot(slot2).data.any { it != 0.0f })
    }

    @Test
    fun `atc global disable is non-refcounted enforces api boundary and resets on stop or release`() {
        val manager = AudioManager(NullAudioFramework(sampleRate = 48000, framesPerBuffer = 480))
        manager.start()
        try {
            // Disabling without Upper permission fails at API boundary
            try {
                manager.setATCEnabled(enabled = false, hasGlobalDisablePermission = false)
                fail("Expected SecurityException when disabling ATC without permission")
            } catch (_: SecurityException) {
                // expected
            }
            assertTrue(manager.atcSystem.isEnabled())

            // Multiple disables followed by a single enable immediately re-enables (NOT refcounted)
            assertTrue(manager.setATCEnabled(enabled = false, hasGlobalDisablePermission = true))
            assertTrue(manager.setATCEnabled(enabled = false, hasGlobalDisablePermission = true))
            assertFalse(manager.atcSystem.isEnabled())
            assertTrue(manager.setATCEnabled(enabled = true, hasGlobalDisablePermission = false))
            assertTrue(manager.atcSystem.isEnabled())

            // Engine stop resets ATC back to enabled & clears overrides
            manager.setATCEnabled(enabled = false, hasGlobalDisablePermission = true)
            manager.atcSystem.setHandleOverride(99L, AtcOverrideMode.PROTECTED)
            manager.stop()
            assertTrue(manager.atcSystem.isEnabled())
            assertEquals(AtcOverrideMode.NONE, manager.atcSystem.getHandleOverride(99L))
        } finally {
            manager.release()
        }
        assertTrue(manager.atcSystem.isEnabled())
    }

    @Test
    fun `atc thresholds respect configurable engine floor`() {
        val atc = AtcSystem()
        // Engine floor enabled at 2% prevents lowering cullRatio to 0.5%
        val clamped = atc.configureThresholds(cullRatio = 0.005f, restoreRatio = 0.01f)
        assertEquals(0.02f, clamped.cullRatio, 1e-4f)
        assertEquals(0.02f, clamped.restoreRatio, 1e-4f)

        // Disabling engine floor allows custom lower cull threshold
        val custom = atc.configureThresholds(
            cullRatio = 0.005f,
            restoreRatio = 0.015f,
            engineFloorEnabled = false,
            engineFloorRatio = 0.02f
        )
        assertEquals(0.005f, custom.cullRatio, 1e-4f)
        assertEquals(0.015f, custom.restoreRatio, 1e-4f)
        assertFalse(custom.engineFloorEnabled)
    }
}
