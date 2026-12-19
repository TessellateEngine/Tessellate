// Total tests in this file: 14
package com.nitrous.tessellate.audio

import com.nitrous.tessellate.math.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM verification suite for TDD-033.5 Part B — Voice Management Layer:
 * - B1: Voice tiering (sound count default, frame time override) & profiles (64/128/256/512/Lubricious)
 * - B2: Priority formula, locked 10-genre hierarchy, W weighting, allocation order, priority reserve
 * - B3: Sum-mixed voices (3-part trigger, sum_mixable opt-out, dynamic centroid, callback voice reduction)
 */
class Tdd0335PartBVoiceManagementTest {

    private fun testClip(): AudioClipData = WavSoundDecoder.generateSine(440.0, 0.25, 48000)

    private fun makeVoice(
        id: Long,
        soundId: String = "mob:hound_growl",
        pos: Vec3? = Vec3(5.0, 64.0, 5.0),
        volume: Float = 0.8f,
        genre: SoundGenre = SoundGenre.MONSTER,
        importance: Float = 5.0f,
        sumMixable: Boolean = true,
        category: SoundCategory = SoundCategory.SFX
    ): ActiveVoice {
        return ActiveVoice(
            handle = SoundHandle(id, "test_mod"),
            soundId = soundId,
            file = "builtin://sine",
            category = category,
            clip = testClip(),
            maxDistance = 64.0f,
            isMusic = (genre == SoundGenre.MUSIC),
            initialPosition = pos,
            initialVolume = volume,
            initialPitch = 1.0f,
            initialLooping = true,
            genre = genre,
            importance = importance,
            sumMixable = sumMixable
        )
    }

    // =========================================================================
    // B1 — Voice Tiering & Pool Profiles
    // =========================================================================

    @Test
    fun `tier selection defaults to sound count and frame time override drops tier regardless of sound count`() {
        val tiering = VoiceTieringSystem()
        assertEquals(TierSelectionSignal.SOUND_COUNT, tiering.tierSelectionSignal)

        assertEquals(VoiceTier.TIER_0, tiering.selectTier(activeSoundCount = 10, frameTimeMs = 40.0f))
        assertEquals(VoiceTier.TIER_1, tiering.selectTier(activeSoundCount = 32, frameTimeMs = 8.0f))
        assertEquals(VoiceTier.TIER_2, tiering.selectTier(activeSoundCount = 64, frameTimeMs = 8.0f))
        assertEquals(VoiceTier.TIER_3, tiering.selectTier(activeSoundCount = 128, frameTimeMs = 8.0f))

        // Player override to FRAME_TIME drops tier on slow frames even with only 1 voice
        tiering.tierSelectionSignal = TierSelectionSignal.FRAME_TIME
        assertEquals(VoiceTier.TIER_0, tiering.selectTier(activeSoundCount = 200, frameTimeMs = 8.0f))
        assertEquals(VoiceTier.TIER_1, tiering.selectTier(activeSoundCount = 1, frameTimeMs = 17.5f))
        assertEquals(VoiceTier.TIER_2, tiering.selectTier(activeSoundCount = 1, frameTimeMs = 25.0f))
        assertEquals(VoiceTier.TIER_3, tiering.selectTier(activeSoundCount = 1, frameTimeMs = 35.0f))
    }

    @Test
    fun `voice pool profiles support 64 128 256 512 and lubricious custom slider`() {
        assertEquals(64, VoicePoolProfile.LOW.targetVoices)
        assertEquals(128, VoicePoolProfile.MEDIUM.targetVoices)
        assertEquals(256, VoicePoolProfile.HIGH.targetVoices)
        assertEquals(512, VoicePoolProfile.ULTRA.targetVoices)

        val tiering = VoiceTieringSystem(initialHardwareMaxVoices = 1024)
        assertEquals(64, tiering.setPlayerProfileOverride(VoicePoolProfile.LOW))
        assertEquals(128, tiering.setPlayerProfileOverride(VoicePoolProfile.MEDIUM))
        assertEquals(256, tiering.setPlayerProfileOverride(VoicePoolProfile.HIGH))
        assertEquals(512, tiering.setPlayerProfileOverride(VoicePoolProfile.ULTRA))

        // Lubricious custom slider clamped to AudioCapabilities.maxVoices (1024)
        assertEquals(777, tiering.setPlayerProfileOverride(VoicePoolProfile.LUBRICIOUS, customLubriciousVoices = 777))
        assertEquals(1024, tiering.setPlayerProfileOverride(VoicePoolProfile.LUBRICIOUS, customLubriciousVoices = 9999))
    }

    @Test
    fun `default profile auto-selection requires benchmark stability and respects player override`() {
        val tiering = VoiceTieringSystem()
        // Advertised 512, but benchmark only stable at 180 -> selects MEDIUM (128), NOT ULTRA!
        assertEquals(
            VoicePoolProfile.MEDIUM,
            tiering.applyBenchmarkSelection(advertisedMaxVoices = 512, stableTestedVoices = 180)
        )
        assertEquals(VoicePoolProfile.MEDIUM, tiering.autoSelectedProfile)
        assertEquals(128, tiering.resolveTargetVoiceBudget())

        // Severe underruns step down one tier for safety
        assertEquals(
            VoicePoolProfile.LOW,
            tiering.applyBenchmarkSelection(
                advertisedMaxVoices = 512,
                stableTestedVoices = 180,
                hasSevereUnderruns = true
            )
        )

        // Player override takes precedence over auto-selection until cleared
        assertEquals(256, tiering.setPlayerProfileOverride(VoicePoolProfile.HIGH))
        assertEquals(VoicePoolProfile.HIGH, tiering.activeProfile())
        tiering.setPlayerProfileOverride(null)
        assertEquals(VoicePoolProfile.LOW, tiering.activeProfile())
    }

    // =========================================================================
    // B2 — Priority, Genre Hierarchy, W Weighting, Allocation Order & Reserve
    // =========================================================================

    @Test
    fun `priority formula matches P equals V_effective times GenreBase times Importance times W`() {
        val tiering = VoiceTieringSystem()
        val p = tiering.computePriority(
            vEffective = 0.5f,
            genre = SoundGenre.MONSTER, // locked A2 base 0.50
            importance = 4.0f,
            weightW = 0.90f
        )
        // 0.5 * (0.50 * 4.0) * 0.90 = 0.90
        assertEquals(0.90f, p, 1e-4f)
    }

    @Test
    fun `genre hierarchy matches locked 10-genre order and player vs voice distinction`() {
        val expectedOrder = listOf(
            SoundGenre.UI,
            SoundGenre.MUSIC,
            SoundGenre.PLAYER,
            SoundGenre.VOICE,
            SoundGenre.MONSTER,
            SoundGenre.ANIMAL,
            SoundGenre.MACHINE,
            SoundGenre.ENVIRONMENT,
            SoundGenre.AMBIENT,
            SoundGenre.OTHER
        )
        assertEquals(expectedOrder, SoundGenre.entries.sortedBy { it.rank })
        val expectedBase = mapOf(
            SoundGenre.UI to 1.00f,
            SoundGenre.MUSIC to 0.90f,
            SoundGenre.PLAYER to 0.80f,
            SoundGenre.VOICE to 0.70f,
            SoundGenre.MONSTER to 0.50f,
            SoundGenre.ANIMAL to 0.45f,
            SoundGenre.MACHINE to 0.40f,
            SoundGenre.ENVIRONMENT to 0.30f,
            SoundGenre.AMBIENT to 0.25f,
            SoundGenre.OTHER to 0.20f
        )
        for ((genre, base) in expectedBase) {
            assertEquals("Locked A2 GenreBase mismatch for $genre", base, genre.basePriority, 1e-4f)
        }
        for (i in 0 until expectedOrder.size - 1) {
            assertTrue(
                "${expectedOrder[i]} basePriority must exceed ${expectedOrder[i + 1]}",
                expectedOrder[i].basePriority > expectedOrder[i + 1].basePriority
            )
        }
        // Player-produced sounds (hurt/cough) rank strictly above spoken Voice dialogue
        assertTrue(SoundGenre.PLAYER.basePriority > SoundGenre.VOICE.basePriority)
        assertTrue(SoundGenre.PLAYER.isProtectedByDefault)
        assertFalse(SoundGenre.VOICE.isProtectedByDefault)
    }

    @Test
    fun `same importance ranks UI above monster while high-importance monster outranks low-importance UI`() {
        val tiering = VoiceTieringSystem()
        val uiSame = tiering.computePriority(1.0f, SoundGenre.UI, importance = 5.0f, weightW = 1.0f)
        val monsterSame = tiering.computePriority(1.0f, SoundGenre.MONSTER, importance = 5.0f, weightW = 1.0f)
        assertTrue("With identical Importance, UI ($uiSame) > Monster ($monsterSame)", uiSame > monsterSame)

        // GenreBase is a baseline, not a guarantee in the multiplier
        val lowUi = tiering.computePriority(1.0f, SoundGenre.UI, importance = 1.0f, weightW = 1.0f) // 10
        val highMonster = tiering.computePriority(1.0f, SoundGenre.MONSTER, importance = 10.0f, weightW = 1.0f) // 60
        assertTrue("High-importance Monster ($highMonster) can outrank low-importance UI ($lowUi)", highMonster > lowUi)
    }

    @Test
    fun `weighting W shifts toward cheaper voices under performance pressure`() {
        val tiering = VoiceTieringSystem()
        // Appendix A3: below 70% pressure -> Q = 0 -> W = 1.0 for both cheap and expensive voices
        assertEquals(0.0f, tiering.computePressureActivationQ(0.0f), 1e-4f)
        assertEquals(0.0f, tiering.computePressureActivationQ(0.69f), 1e-4f)
        assertEquals(1.0f, tiering.computeWeightW(pressure = 0.0f, processingCost = 0.1f), 1e-4f)
        assertEquals(1.0f, tiering.computeWeightW(pressure = 0.65f, processingCost = 1.0f), 1e-4f)

        // 70–100% linear ramp (85% -> Q = 0.5) and above 100% clamped to Q = 1.0
        assertEquals(0.5f, tiering.computePressureActivationQ(0.85f), 1e-4f)
        assertEquals(1.0f, tiering.computePressureActivationQ(1.25f), 1e-4f)

        // Locked A3 example at max pressure (Q = 1.0): cheap (C=0.1) W = 0.98, expensive (C=1.0) W = 0.80
        val wCheap = tiering.computeWeightW(pressure = 1.0f, processingCost = 0.1f)
        val wExpensive = tiering.computeWeightW(pressure = 1.0f, processingCost = 1.0f)
        assertEquals(0.98f, wCheap, 1e-4f)
        assertEquals(0.80f, wExpensive, 1e-4f)
        assertTrue("Cheap voice W ($wCheap) must exceed expensive voice W ($wExpensive)", wCheap > wExpensive)
    }

    @Test
    fun `resource allocation follows locked order cull then steal then degrade then protect`() {
        val tiering = VoiceTieringSystem()
        val atc = AtcSystem()
        val inaudible = makeVoice(1L, volume = 0.5f, genre = SoundGenre.AMBIENT, importance = 1.0f).apply {
            vEffective = 0.001f // culled by ATC
        }
        val lowMonster = makeVoice(2L, volume = 0.8f, genre = SoundGenre.OTHER, importance = 0.5f).apply {
            vEffective = 0.8f
        }
        val medMonster = makeVoice(3L, volume = 0.8f, genre = SoundGenre.MONSTER, importance = 4.0f).apply {
            vEffective = 0.8f
        }
        val uiClick = makeVoice(4L, soundId = "ui:click", pos = null, volume = 1.0f, genre = SoundGenre.UI, importance = 9.0f, sumMixable = false).apply {
            vEffective = 1.0f
        }

        val stolen = ArrayList<Long>()
        val report = tiering.runAllocationPass(
            voices = listOf(inaudible, lowMonster, medMonster, uiClick),
            voiceBudget = 2,
            atcSystem = atc,
            onStealVoice = { v ->
                stolen.add(v.handle.id)
                v.isPlaying = false
            }
        )

        assertEquals(
            listOf(AllocationStep.CULL, AllocationStep.STEAL, AllocationStep.DEGRADE, AllocationStep.PROTECT),
            report.stepsExecuted
        )
        assertEquals(1, report.culledCount)
        assertTrue(inaudible.isCulledByAtc)
        assertEquals(listOf(2L), stolen) // lowest-priority non-protected individual stolen
        assertTrue(uiClick.isPlaying)
        assertTrue(uiClick.isProtectedPriority)
        assertTrue(report.protectedCount >= 1)
    }

    @Test
    fun `priority reserve prevents low-priority voices from consuming reserved capacity`() {
        val vm = VoiceManager(initialHardwareMaxVoices = 10)
        vm.setVoiceBudget(10)
        vm.priorityReserveCount = 3 // ordinary voices capped at 7; 3 slots reserved for UI/protected

        val clip = testClip()
        // Spawn 12 ordinary monster voices -> only 7 may occupy the pool
        for (i in 1..12) {
            vm.spawnVoice(
                event = SoundEvent("mob:grunt_$i", "sine.wav", Vec3(2.0, 64.0, 2.0), 0.7f, 1.0f, true, SoundCategory.SFX, genre = SoundGenre.MONSTER, importance = 3.0f),
                ownerModId = "m1",
                clip = clip
            )
        }
        assertEquals(7, vm.activeVoiceCount())

        // Now spawn 3 protected UI sounds -> all 3 fit cleanly into the reserved slots!
        val uiHandles = (1..3).map { i ->
            vm.spawnVoice(
                event = SoundEvent("ui:click_$i", "sine.wav", null, 1.0f, 1.0f, false, SoundCategory.SFX, genre = SoundGenre.UI, importance = 8.0f, sumMixable = false),
                ownerModId = "ui",
                clip = clip
            )
        }
        assertEquals(10, vm.activeVoiceCount())
        for (h in uiHandles) {
            assertTrue("Protected UI handle must remain active", vm.isPlaying(h.id))
        }
    }

    // =========================================================================
    // B3 — Sum-Mixed Voices & Dynamic Centroid Approximation
    // =========================================================================

    @Test
    fun `sum-mix trigger requires same cell near each other more than 5 simultaneous and sane`() {
        val sumMixer = SumMixingSystem(
            SumMixConfig(
                distanceThresholdBlocks = 8.0f,
                centroidMinDistanceBlocks = 0.0f,
                centroidMaxDistanceBlocks = 0.0f // force centroid collapse whenever triggered
            )
        )
        val listener = Vec3(50.0, 64.0, 50.0)

        // Exactly 5 voices does NOT trigger (> 5 required)
        val fiveVoices = (1..5).map { makeVoice(it.toLong(), pos = Vec3(5.2, 64.0, 5.2)) }
        val plan5 = sumMixer.buildPlan(fiveVoices, listener)
        assertEquals(0, plan5.sumMixedGroups.size)
        assertEquals(5, plan5.effectiveCallbackVoices)

        // 6 voices in same cell (5, 5), near each other, same sound & genre, sum_mixable = true -> TRIGGERS!
        val sixVoices = (1..6).map { makeVoice(it.toLong(), pos = Vec3(5.1 + it * 0.05, 64.0, 5.2)) }
        val plan6 = sumMixer.buildPlan(sixVoices, listener)
        assertEquals(1, plan6.sumMixedGroups.size)
        assertEquals(6, plan6.totalLogicalVoices)
        assertEquals(1, plan6.effectiveCallbackVoices)
        assertTrue(plan6.sumMixedGroups.first().usesCentroidApproximation)

        // Spread voices into different cells -> does NOT trigger
        val spreadVoices = (1..6).map { makeVoice(it.toLong(), pos = Vec3(it.toDouble() * 2.0, 64.0, 5.0)) }
        val planSpread = sumMixer.buildPlan(spreadVoices, listener)
        assertEquals(0, planSpread.sumMixedGroups.size)
        assertEquals(6, planSpread.effectiveCallbackVoices)

        // Different soundIds in same cell -> fails "sane" homogeneity check
        val mixedIds = (1..6).map { makeVoice(it.toLong(), soundId = "mob:s_$it", pos = Vec3(5.2, 64.0, 5.2)) }
        val planMixed = sumMixer.buildPlan(mixedIds, listener)
        assertEquals(0, planMixed.sumMixedGroups.size)
        assertEquals(6, planMixed.effectiveCallbackVoices)
    }

    @Test
    fun `sum_mixable false opts out UI clicks while hound growls sum-mix cleanly`() {
        val sumMixer = SumMixingSystem(
            SumMixConfig(centroidMinDistanceBlocks = 0.0f, centroidMaxDistanceBlocks = 0.0f)
        )
        val uiClicks = (1..8).map {
            makeVoice(
                id = it.toLong(),
                soundId = "ui:click",
                pos = Vec3(5.2, 64.0, 5.2),
                genre = SoundGenre.UI,
                sumMixable = false
            )
        }
        val optOutMonsters = (101..108).map {
            makeVoice(
                id = it.toLong(),
                soundId = "mob:boss_roar",
                pos = Vec3(5.2, 64.0, 5.2),
                genre = SoundGenre.MONSTER,
                sumMixable = false
            )
        }
        val houndGrowls = (201..208).map {
            makeVoice(
                id = it.toLong(),
                soundId = "mob:hound_growl",
                pos = Vec3(5.2, 64.0, 5.2),
                genre = SoundGenre.MONSTER,
                sumMixable = true
            )
        }

        val plan = sumMixer.buildPlan(uiClicks + optOutMonsters + houndGrowls, Vec3(40.0, 64.0, 40.0))
        assertEquals(1, plan.sumMixedGroups.size)
        assertEquals("mob:hound_growl", plan.sumMixedGroups.first().representative.soundId)
        assertEquals(24, plan.totalLogicalVoices)
        assertEquals(17, plan.effectiveCallbackVoices) // 8 UI + 8 boss + 1 summed hound group
    }

    @Test
    fun `centroid approximation respects dynamic min max thresholds and stacked entity counts`() {
        val sumMixer = SumMixingSystem(
            SumMixConfig(
                centroidMinDistanceBlocks = 0.0f,
                centroidMaxDistanceBlocks = 60.0f,
                stackedEntityThreshold = 12
            )
        )
        val group8 = (1..8).map { makeVoice(it.toLong(), pos = Vec3(5.3, 64.0, 5.3)) }

        // Between min (0) and max (60) with moderate size (8 < 12) -> individual spatialization
        val midPlan = sumMixer.buildPlan(group8, Vec3(30.0, 64.0, 5.3))
        assertEquals(1, midPlan.sumMixedGroups.size)
        assertFalse(midPlan.sumMixedGroups.first().usesCentroidApproximation)
        assertEquals(8, midPlan.effectiveCallbackVoices)

        // Beyond max (60 blocks) -> group centroid approximation!
        val farPlan = sumMixer.buildPlan(group8, Vec3(80.0, 64.0, 5.3))
        assertTrue(farPlan.sumMixedGroups.first().usesCentroidApproximation)
        assertEquals(1, farPlan.effectiveCallbackVoices)

        // Substantial stacked entities (14 >= 12) triggers centroid even inside min/max range
        val group14 = (1..14).map { makeVoice(it.toLong(), pos = Vec3(5.3, 64.0, 5.3)) }
        val stackedPlan = sumMixer.buildPlan(group14, Vec3(20.0, 64.0, 5.3))
        assertTrue(stackedPlan.sumMixedGroups.first().usesCentroidApproximation)
        assertEquals(1, stackedPlan.effectiveCallbackVoices)

        // Below player-configured min (15 blocks) keeps individual spatialization even when stacked
        sumMixer.setCentroidRange(minBlocks = 15.0f, maxBlocks = 60.0f)
        val closePlan = sumMixer.buildPlan(group14, Vec3(10.0, 64.0, 5.3))
        assertFalse(closePlan.sumMixedGroups.first().usesCentroidApproximation)
        assertEquals(14, closePlan.effectiveCallbackVoices)
    }

    @Test
    fun `sum-mixing reduces effective callback voice count inside AudioMixer`() {
        val vm = VoiceManager()
        val pool = AudioBufferPool(slotCount = 4, maxFramesPerBuffer = 256, channels = 2)
        val freeQ = AudioBufferQueue(4)
        val readyQ = AudioBufferQueue(4)
        pool.seedFreeQueue(freeQ)
        val spatial = SpatialAudioSystem()
        val atc = AtcSystem()
        val tiering = VoiceTieringSystem()
        val sumMixer = SumMixingSystem(
            SumMixConfig(centroidMinDistanceBlocks = 0.0f, centroidMaxDistanceBlocks = 10.0f)
        )
        val mixer = AudioMixer(vm, pool, freeQ, readyQ, spatial, atc, tiering, sumMixer)
        spatial.updateListener(SpatialListenerState.fromPositionAndForward(Vec3(0.0, 64.0, 0.0), Vec3(0.0, 0.0, -1.0)))

        val clip = testClip()
        // 8 hounds howling together in cell (12, 0), > 10 blocks away from listener
        for (i in 1..8) {
            vm.spawnVoice(
                event = SoundEvent(
                    id = "mob:hound_growl",
                    file = "builtin://sine",
                    position = Vec3(12.2 + i * 0.05, 64.0, 0.2),
                    volume = 0.9f,
                    pitch = 1.0f,
                    looping = true,
                    category = SoundCategory.SFX,
                    genre = SoundGenre.MONSTER,
                    importance = 5.0f,
                    sumMixable = true
                ),
                ownerModId = "m1",
                clip = clip
            )
        }

        // Disable ATC so all 8 stay audible even at 12 blocks
        atc.setEnabled(false)
        val slotIdx = mixer.mixNextBlock(48000, 128)
        assertTrue(slotIdx >= 0)
        assertEquals(8, mixer.getLastLogicalVoiceCount())
        assertEquals(1, mixer.getLastEffectiveCallbackVoiceCount())
        assertEquals(1, mixer.getLastSumMixedGroupCount())
        assertTrue("Summed group must still render audible PCM", pool.slot(slotIdx).data.any { it != 0.0f })
    }

    @Test
    fun `SoundRegistry parses genre importance and sum_mixable JSON fields with defaults`() {
        val reg = SoundRegistry()
        val uiDef = reg.registerSoundJson(
            """{"id":"ui:btn","file":"builtin://sine","category":"sfx","genre":"ui","importance":9.5,"sum_mixable":false}""",
            callingModId = "ui_mod"
        )
        assertEquals(SoundGenre.UI, uiDef.genre)
        assertEquals(9.5f, uiDef.importance, 1e-4f)
        assertFalse(uiDef.sumMixable)

        val houndDef = reg.registerSoundJson(
            """{"id":"mob:hound","file":"builtin://noise","category":"sfx","genre":"monster"}""",
            callingModId = "mob_mod"
        )
        assertEquals(SoundGenre.MONSTER, houndDef.genre)
        assertEquals(VoiceTieringSystem.DEFAULT_IMPORTANCE, houndDef.importance, 1e-4f)
        assertTrue(houndDef.sumMixable) // default true
    }
}
