// Total tests in this file: 3
package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.audio.NullAudioFramework
import com.nitrous.tessellate.audio.VoicePoolProfile
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.math.Vec3
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModConsentStore
import com.nitrous.tessellate.modding.ModManifestPermissions
import com.nitrous.tessellate.modding.ModRegistry
import com.nitrous.tessellate.modding.ModScanner
import com.nitrous.tessellate.save.WorldSaveManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Robolectric integration tests connecting TDD-033.5 Part B voice management
 * with Lua Audio Mod API and TDD-033.5 Part A spatial/ATC pipeline.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0335PartBIntegrationTest {

    private lateinit var context: Context
    private lateinit var baseFilesDir: File
    private lateinit var modsDir: File
    private lateinit var engine: TessellateEngine

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        baseFilesDir = WorldSaveManager.getBaseFilesDir(context)
        modsDir = File(baseFilesDir, ModScanner.MODS_DIR_NAME)
        cleanAll()
        engine = TessellateEngine(
            context = context,
            audioBackend = NullAudioFramework(sampleRate = 48000, framesPerBuffer = 480, maxVoices = 256)
        )
    }

    @After
    fun tearDown() {
        engine.onDestroy()
        cleanAll()
    }

    private fun cleanAll() {
        modsDir.deleteRecursively()
        File(baseFilesDir, ModRegistry.MODS_STATE_FILE_NAME).delete()
        File(baseFilesDir, ModConsentStore.CONSENTS_FILE_NAME).delete()
    }

    @Test
    fun `audio registerSound parses genre importance and sum_mixable and exposes them via Lua`() {
        val rt = engine.luaModRuntime
        val caps = setOf(
            ModCapabilities.AUDIO_PLAY,
            ModCapabilities.AUDIO_REGISTER,
            ModCapabilities.AUDIO_QUERY
        )
        rt.loadMod(
            "m_partb",
            """
                audio.registerSound('{"id":"m_partb:click","file":"builtin://sine","category":"sfx","genre":"ui","importance":8.5,"sum_mixable":false}')
                audio.registerSound('{"id":"m_partb:hound","file":"builtin://noise","category":"sfx","genre":"monster","importance":4.0,"sum_mixable":true}')
                audio.playSound("m_partb:click", 1.0, 1.0)
                audio.playSoundAt("m_partb:hound", 2, 64, 0, 0.9, 1.0)
            """.trimIndent(),
            manifestPermissions = ModManifestPermissions(capabilities = caps)
        )

        val list = rt.evalInMod("m_partb", "return audio.getActiveSounds()").checktable()
        assertEquals(2, list.length())
        val first = list.get(1).checktable()
        val second = list.get(2).checktable()
        assertEquals("ui", first.get("genre").tojstring())
        assertEquals(8.5, first.get("importance").todouble(), 1e-4)
        assertFalse(first.get("sumMixable").toboolean())
        assertTrue(first.get("protectedPriority").toboolean())

        assertEquals("monster", second.get("genre").tojstring())
        assertEquals(4.0, second.get("importance").todouble(), 1e-4)
        assertTrue(second.get("sumMixable").toboolean())
    }

    @Test
    fun `priority reserve protects UI sounds played through Lua during heavy monster swarm`() {
        engine.audioManager.setVoicePoolProfile(VoicePoolProfile.LUBRICIOUS, customLubriciousVoices = 12)
        engine.audioManager.setPriorityReserveCount(4)

        val rt = engine.luaModRuntime
        val caps = setOf(
            ModCapabilities.AUDIO_PLAY,
            ModCapabilities.AUDIO_LOOP,
            ModCapabilities.AUDIO_REGISTER,
            ModCapabilities.AUDIO_QUERY
        )
        rt.loadMod(
            "swarm_mod",
            """
                audio.registerSound('{"id":"swarm_mod:grunt","file":"builtin://noise","genre":"monster","importance":2.0,"sum_mixable":true}')
                audio.registerSound('{"id":"swarm_mod:ui_ping","file":"builtin://sine","genre":"ui","importance":9.0,"sum_mixable":false}')
                for i = 1, 15 do
                    audio.playLoop("swarm_mod:grunt", 1, 64, 1, 0.8, 1.0)
                end
            """.trimIndent(),
            manifestPermissions = ModManifestPermissions(capabilities = caps)
        )
        assertEquals(8, engine.audioManager.voiceManager.activeVoiceCount())

        rt.evalInMod("swarm_mod", "uiHandle = audio.playSound('swarm_mod:ui_ping', 1.0, 1.0)")
        assertTrue(rt.evalInMod("swarm_mod", "return audio.isPlaying(uiHandle)").toboolean())
        assertEquals(9, engine.audioManager.voiceManager.activeVoiceCount())
    }

    @Test
    fun `sum-mixed hound growls collapse effective mixer voices while UI clicks stay individual`() {
        engine.audioManager.atcSystem.setEnabled(false)
        engine.audioManager.setSumMixCentroidRange(minBlocks = 0.0f, maxBlocks = 10.0f)
        engine.audioManager.updateListenerTransform(Vec3(0.0, 64.0, 0.0), Vec3(0.0, 0.0, -1.0))

        val rt = engine.luaModRuntime
        val caps = setOf(
            ModCapabilities.AUDIO_PLAY,
            ModCapabilities.AUDIO_LOOP,
            ModCapabilities.AUDIO_REGISTER,
            ModCapabilities.AUDIO_QUERY
        )
        rt.loadMod(
            "pack_mod",
            """
                audio.registerSound('{"id":"pack_mod:growl","file":"builtin://sine","genre":"monster","importance":4.0,"sum_mixable":true}')
                audio.registerSound('{"id":"pack_mod:ui","file":"builtin://sine","genre":"ui","importance":8.0,"sum_mixable":false}')
                for i = 1, 8 do
                    audio.playLoop("pack_mod:growl", 15.2, 64, 0.2, 0.8, 1.0)
                end
                audio.playSound("pack_mod:ui", 1.0, 1.0)
            """.trimIndent(),
            manifestPermissions = ModManifestPermissions(capabilities = caps)
        )

        // Recycle buffer slots consumed by NullAudioFramework's lack of a real-time consumer thread
        while (true) {
            val slot = engine.audioManager.readyQueue.poll()
            if (slot == com.nitrous.tessellate.audio.AudioBufferQueue.EMPTY) break
            engine.audioManager.freeQueue.offer(slot)
        }
        assertEquals(1, engine.audioManager.pumpMixer(1))
        assertEquals(9, engine.audioManager.mixer.getLastLogicalVoiceCount())
        assertEquals(2, engine.audioManager.mixer.getLastEffectiveCallbackVoiceCount()) // 1 summed pack + 1 UI click
        assertEquals(1, engine.audioManager.mixer.getLastSumMixedGroupCount())
    }
}
