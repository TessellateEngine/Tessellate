package com.nitrous.tessellate.modding

import com.nitrous.tessellate.audio.AudioManager
import com.nitrous.tessellate.audio.HandleOwnershipDeniedException
import com.nitrous.tessellate.audio.SoundCategory
import com.nitrous.tessellate.audio.SoundHandle
import com.nitrous.tessellate.audio.VoiceSnapshot
import com.nitrous.tessellate.math.Vec3
import org.luaj.vm2.LuaError
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.Varargs
import org.luaj.vm2.lib.OneArgFunction
import org.luaj.vm2.lib.TwoArgFunction
import org.luaj.vm2.lib.VarArgFunction
import org.luaj.vm2.lib.ZeroArgFunction

/**
 * Builds the native LuaKT `audio` and `mod` global namespaces (TDD-033 Part 4),
 * enforcing per-mod capabilities, strict mod-scoped [SoundHandle] ownership,
 * and `type = "engine"` gates for `engine.audio.*` APIs.
 */
object LuaAudioApi {

    fun buildModNamespaceTable(
        onManifestDeclared: (declaredType: ModType, declaredCapabilities: Set<String>) -> Unit
    ): LuaTable {
        val table = LuaTable()
        table.set("manifest", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                val tbl = arg.checktable()
                val rawType = tbl.get("type").optjstring("content")
                val parsedType = ModType.fromWireName(rawType)
                val capsTbl = tbl.get("capabilities")
                val declaredCaps = LinkedHashSet<String>()
                if (capsTbl.istable()) {
                    val t = capsTbl.checktable()
                    for (k in t.keys()) {
                        val cap = t.get(k).optjstring("").trim()
                        if (cap.isNotEmpty() && ModCapabilities.isKnownCapability(cap)) {
                            declaredCaps.add(cap)
                        }
                    }
                }
                onManifestDeclared(parsedType, declaredCaps)
                return LuaValue.TRUE
            }
        })
        return table
    }

    fun buildAudioTable(
        modId: String,
        audioManager: AudioManager,
        hasCapability: (String) -> Boolean,
        requireCapability: (String) -> Unit,
        requireEngineCapability: (String) -> Unit
    ): LuaTable {
        val table = LuaTable()

        fun crossModAllowed(): Boolean = hasCapability(ModCapabilities.AUDIO_CROSS_MOD)

        fun <T> runOwnershipGuarded(block: () -> T): T {
            return try {
                block()
            } catch (e: HandleOwnershipDeniedException) {
                throw PermissionDeniedLuaError(e.message ?: "Permission Denied: handle does not belong to this mod.")
            } catch (e: SecurityException) {
                throw PermissionDeniedLuaError(e.message ?: "Permission Denied.")
            }
        }

        // =====================================================================
        // 4.1 Basic playback (audio.play)
        // =====================================================================

        table.set("playSound", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireCapability(ModCapabilities.AUDIO_PLAY)
                val id = args.checkjstring(1).trim()
                if (id.isEmpty()) throw LuaError("audio.playSound: sound id must not be empty.")
                val volume = optFiniteFloat(args.arg(2), 1.0f, "volume").coerceIn(0.0f, 1.0f)
                val pitch = optFiniteFloat(args.arg(3), 1.0f, "pitch").coerceIn(0.5f, 2.0f)
                val handle = audioManager.playSound(
                    soundId = id,
                    ownerModId = modId,
                    position = null,
                    volume = volume,
                    pitch = pitch,
                    looping = false
                )
                return handleToLuaTable(handle)
            }
        })

        table.set("playSoundAt", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireCapability(ModCapabilities.AUDIO_PLAY)
                val id = args.checkjstring(1).trim()
                if (id.isEmpty()) throw LuaError("audio.playSoundAt: sound id must not be empty.")
                val x = checkFiniteDouble(args.arg(2), "x")
                val y = checkFiniteDouble(args.arg(3), "y")
                val z = checkFiniteDouble(args.arg(4), "z")
                val volume = optFiniteFloat(args.arg(5), 1.0f, "volume").coerceIn(0.0f, 1.0f)
                val pitch = optFiniteFloat(args.arg(6), 1.0f, "pitch").coerceIn(0.5f, 2.0f)
                val handle = audioManager.playSound(
                    soundId = id,
                    ownerModId = modId,
                    position = Vec3(x, y, z),
                    volume = volume,
                    pitch = pitch,
                    looping = false
                )
                return handleToLuaTable(handle)
            }
        })

        table.set("stopSound", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireCapability(ModCapabilities.AUDIO_PLAY)
                val handle = parseHandle(arg)
                val stopped = runOwnershipGuarded {
                    audioManager.stopSound(handle, modId, crossModAllowed())
                }
                return LuaValue.valueOf(stopped)
            }
        })

        table.set("stopAll", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(ModCapabilities.AUDIO_PLAY)
                val count = audioManager.stopAllForMod(modId)
                return LuaValue.valueOf(count)
            }
        })

        // =====================================================================
        // 4.2 Looping / dynamic sounds (audio.loop)
        // =====================================================================

        table.set("playLoop", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireCapability(ModCapabilities.AUDIO_LOOP)
                val id = args.checkjstring(1).trim()
                if (id.isEmpty()) throw LuaError("audio.playLoop: sound id must not be empty.")
                val pos = if (!args.arg(2).isnil() && !args.arg(3).isnil() && !args.arg(4).isnil()) {
                    Vec3(
                        checkFiniteDouble(args.arg(2), "x"),
                        checkFiniteDouble(args.arg(3), "y"),
                        checkFiniteDouble(args.arg(4), "z")
                    )
                } else {
                    null
                }
                val volume = optFiniteFloat(args.arg(5), 1.0f, "volume").coerceIn(0.0f, 1.0f)
                val pitch = optFiniteFloat(args.arg(6), 1.0f, "pitch").coerceIn(0.5f, 2.0f)
                val handle = audioManager.playSound(
                    soundId = id,
                    ownerModId = modId,
                    position = pos,
                    volume = volume,
                    pitch = pitch,
                    looping = true
                )
                return handleToLuaTable(handle)
            }
        })

        table.set("updateLoop", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                requireCapability(ModCapabilities.AUDIO_LOOP)
                val handle = parseHandle(arg1)
                val options = arg2.checktable()

                var updatePosition = false
                var newPos: Vec3? = null
                val posTblVal = options.get("position")
                if (posTblVal.istable()) {
                    val pt = posTblVal.checktable()
                    newPos = Vec3(
                        checkFiniteDouble(pt.get("x"), "position.x"),
                        checkFiniteDouble(pt.get("y"), "position.y"),
                        checkFiniteDouble(pt.get("z"), "position.z")
                    )
                    updatePosition = true
                } else if (!options.get("x").isnil() || !options.get("y").isnil() || !options.get("z").isnil()) {
                    newPos = Vec3(
                        checkFiniteDouble(options.get("x"), "x"),
                        checkFiniteDouble(options.get("y"), "y"),
                        checkFiniteDouble(options.get("z"), "z")
                    )
                    updatePosition = true
                }

                val volVal = options.get("volume")
                val newVol = if (!volVal.isnil()) optFiniteFloat(volVal, 1.0f, "volume") else null
                val pitchVal = options.get("pitch")
                val newPitch = if (!pitchVal.isnil()) optFiniteFloat(pitchVal, 1.0f, "pitch") else null

                val updated = runOwnershipGuarded {
                    audioManager.updateLoop(
                        handle = handle,
                        callingModId = modId,
                        allowCrossMod = crossModAllowed(),
                        position = newPos,
                        updatePosition = updatePosition,
                        volume = newVol,
                        pitch = newPitch
                    )
                }
                return LuaValue.valueOf(updated)
            }
        })

        table.set("stopLoop", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireCapability(ModCapabilities.AUDIO_LOOP)
                val handle = parseHandle(arg)
                val stopped = runOwnershipGuarded {
                    audioManager.stopSound(handle, modId, crossModAllowed())
                }
                return LuaValue.valueOf(stopped)
            }
        })

        // =====================================================================
        // 4.3 Music (audio.music)
        // =====================================================================

        table.set("playMusic", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireCapability(ModCapabilities.AUDIO_MUSIC)
                val id = args.checkjstring(1).trim()
                if (id.isEmpty()) throw LuaError("audio.playMusic: sound id must not be empty.")
                var looping = true
                var volume = 1.0f
                var crossfade = 0.0f
                if (args.narg() >= 2 && args.arg(2).istable()) {
                    val opts = args.checktable(2)
                    if (!opts.get("looping").isnil()) {
                        looping = opts.get("looping").checkboolean()
                    }
                    if (!opts.get("volume").isnil()) {
                        volume = optFiniteFloat(opts.get("volume"), 1.0f, "volume").coerceIn(0.0f, 1.0f)
                    }
                    val cf = if (!opts.get("crossfade").isnil()) opts.get("crossfade") else opts.get("crossfadeSeconds")
                    if (!cf.isnil()) {
                        crossfade = optFiniteFloat(cf, 0.0f, "crossfade").coerceAtLeast(0.0f)
                    }
                }
                val handle = audioManager.playMusic(
                    soundId = id,
                    ownerModId = modId,
                    volume = volume,
                    looping = looping,
                    crossfadeSeconds = crossfade
                )
                return handleToLuaTable(handle)
            }
        })

        table.set("stopMusic", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(ModCapabilities.AUDIO_MUSIC)
                return LuaValue.valueOf(audioManager.stopMusic())
            }
        })

        table.set("getMusicState", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(ModCapabilities.AUDIO_MUSIC)
                val st = audioManager.getMusicState()
                val out = LuaTable()
                out.set("isPlaying", LuaValue.valueOf(st.isPlaying))
                out.set("soundId", st.soundId?.let { LuaValue.valueOf(it) } ?: LuaValue.NIL)
                out.set("handle", st.handle?.let { handleToLuaTable(it) } ?: LuaValue.NIL)
                out.set("volume", LuaValue.valueOf(st.volume.toDouble()))
                out.set("looping", LuaValue.valueOf(st.looping))
                out.set("crossfadeSeconds", LuaValue.valueOf(st.crossfadeSeconds.toDouble()))
                out.set("modId", st.ownerModId?.let { LuaValue.valueOf(it) } ?: LuaValue.NIL)
                return out
            }
        })

        // =====================================================================
        // 4.4 Volume (audio.control)
        // =====================================================================

        table.set("getMasterVolume", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(ModCapabilities.AUDIO_CONTROL)
                return LuaValue.valueOf(audioManager.getMasterVolume().toDouble())
            }
        })

        table.set("setMasterVolume", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireCapability(ModCapabilities.AUDIO_CONTROL)
                val vol = checkFiniteFloat(arg, "volume").coerceIn(0.0f, 1.0f)
                audioManager.setMasterVolume(vol)
                return LuaValue.TRUE
            }
        })

        table.set("getCategoryVolume", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireCapability(ModCapabilities.AUDIO_CONTROL)
                val catName = arg.checkjstring()
                val cat = SoundCategory.fromWireName(catName)
                    ?: throw LuaError("Unknown audio category '$catName'. Expected music, sfx, voice, or ambient.")
                return LuaValue.valueOf(audioManager.getCategoryVolume(cat).toDouble())
            }
        })

        table.set("setCategoryVolume", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                requireCapability(ModCapabilities.AUDIO_CONTROL)
                val catName = arg1.checkjstring()
                val cat = SoundCategory.fromWireName(catName)
                    ?: throw LuaError("Unknown audio category '$catName'. Expected music, sfx, voice, or ambient.")
                val vol = checkFiniteFloat(arg2, "volume").coerceIn(0.0f, 1.0f)
                audioManager.setCategoryVolume(cat, vol)
                return LuaValue.TRUE
            }
        })

        // =====================================================================
        // 4.5 Query (audio.query + cross-mod AUDIO_CROSS_MOD)
        // =====================================================================

        table.set("isPlaying", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireCapability(ModCapabilities.AUDIO_QUERY)
                val handle = parseHandle(arg)
                val playing = runOwnershipGuarded {
                    audioManager.isPlaying(handle, modId, crossModAllowed())
                }
                return LuaValue.valueOf(playing)
            }
        })

        table.set("getActiveSounds", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(ModCapabilities.AUDIO_QUERY)
                val list = audioManager.getActiveSoundsForMod(modId)
                return voiceListToLuaTable(list, includeModId = false)
            }
        })

        table.set("getAllActiveSounds", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(ModCapabilities.AUDIO_CROSS_MOD)
                val list = audioManager.getAllActiveSounds()
                return voiceListToLuaTable(list, includeModId = true)
            }
        })

        table.set("getSoundDuration", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireCapability(ModCapabilities.AUDIO_QUERY)
                val id = arg.checkjstring()
                return LuaValue.valueOf(audioManager.soundRegistry.getDurationSeconds(id))
            }
        })

        table.set("getSoundFiles", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(ModCapabilities.AUDIO_QUERY)
                val out = LuaTable()
                val ids = audioManager.soundRegistry.getRegisteredSoundIds()
                for ((i, id) in ids.withIndex()) {
                    out.set(i + 1, LuaValue.valueOf(id))
                }
                return out
            }
        })

        table.set("getSupportedFormats", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(ModCapabilities.AUDIO_QUERY)
                val out = LuaTable()
                val formats = audioManager.getSupportedFormats()
                for ((i, fmt) in formats.withIndex()) {
                    out.set(i + 1, LuaValue.valueOf(fmt))
                }
                return out
            }
        })

        table.set("getSampleRate", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(ModCapabilities.AUDIO_QUERY)
                return LuaValue.valueOf(audioManager.getSampleRate())
            }
        })

        // =====================================================================
        // 4.6 Registration (audio.register)
        // =====================================================================

        table.set("registerSound", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireCapability(ModCapabilities.AUDIO_REGISTER)
                val jsonString = arg.checkjstring()
                return try {
                    audioManager.soundRegistry.registerSoundJson(jsonString, modId)
                    LuaValue.TRUE
                } catch (se: SecurityException) {
                    throw PermissionDeniedLuaError(se.message ?: "Permission Denied.")
                } catch (e: IllegalArgumentException) {
                    throw LuaError(e.message ?: "Invalid sound registration JSON.")
                }
            }
        })

        table.set("unregisterSound", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireCapability(ModCapabilities.AUDIO_REGISTER)
                val id = arg.checkjstring()
                return try {
                    LuaValue.valueOf(audioManager.soundRegistry.unregisterSound(id, modId))
                } catch (se: SecurityException) {
                    throw PermissionDeniedLuaError(se.message ?: "Permission Denied.")
                }
            }
        })

        // =====================================================================
        // 4.7 Engine intervention (type = "engine" + engine.audio.*)
        // =====================================================================

        fun requireEngineObserveOr(altCapability: String) {
            if (hasCapability(altCapability)) {
                requireEngineCapability(altCapability)
            } else {
                requireEngineCapability(ModCapabilities.ENGINE_AUDIO_ATC_OBSERVE)
            }
        }

        // Tier 0 (observe)
        table.set("getATCState", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireEngineCapability(ModCapabilities.ENGINE_AUDIO_ATC_OBSERVE)
                val out = LuaTable()
                out.set("enabled", LuaValue.FALSE)
                out.set("implemented", LuaValue.FALSE)
                out.set("status", LuaValue.valueOf("not implemented"))
                return out
            }
        })

        table.set("getATCThresholds", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireEngineCapability(ModCapabilities.ENGINE_AUDIO_ATC_OBSERVE)
                val out = LuaTable()
                out.set("implemented", LuaValue.FALSE)
                out.set("status", LuaValue.valueOf("not implemented"))
                return out
            }
        })

        table.set("getVoiceBudget", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireEngineObserveOr(ModCapabilities.ENGINE_AUDIO_VOICE_BUDGET_CONFIGURE)
                val b = audioManager.getVoiceBudget()
                val out = LuaTable()
                out.set("maxVoices", LuaValue.valueOf(b.maxVoices))
                out.set("hardwareMaxVoices", LuaValue.valueOf(b.hardwareMaxVoices))
                return out
            }
        })

        table.set("getVoiceAllocation", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireEngineObserveOr(ModCapabilities.ENGINE_AUDIO_VOICE_BUDGET_CONFIGURE)
                val alloc = audioManager.getVoiceAllocation()
                val out = LuaTable()
                out.set("activeCount", LuaValue.valueOf(alloc.activeCount))
                out.set("maxVoices", LuaValue.valueOf(alloc.maxVoices))
                val catTbl = LuaTable()
                for ((cat, count) in alloc.byCategory) {
                    catTbl.set(cat.wireName, LuaValue.valueOf(count))
                }
                out.set("byCategory", catTbl)
                val modTbl = LuaTable()
                for ((mId, count) in alloc.byMod) {
                    modTbl.set(mId, LuaValue.valueOf(count))
                }
                out.set("byMod", modTbl)
                return out
            }
        })

        table.set("getMixerConfiguration", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireEngineObserveOr(ModCapabilities.ENGINE_AUDIO_MIXER_CONFIGURE)
                val cfg = audioManager.getMixerConfiguration()
                val out = LuaTable()
                out.set("sampleRate", LuaValue.valueOf(cfg.sampleRate))
                out.set("framesPerBuffer", LuaValue.valueOf(cfg.framesPerBuffer))
                out.set("channels", LuaValue.valueOf(cfg.channels))
                out.set("bufferCount", LuaValue.valueOf(cfg.bufferCount))
                out.set("softClip", LuaValue.valueOf(cfg.softClip))
                out.set("atcImplemented", LuaValue.valueOf(cfg.atcImplemented))
                out.set("sumMixingImplemented", LuaValue.valueOf(cfg.sumMixingImplemented))
                out.set("adaptiveSampleRateImplemented", LuaValue.valueOf(cfg.adaptiveSampleRateImplemented))
                return out
            }
        })

        // Tier 1 (configure)
        table.set("setATCThresholds", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireEngineCapability(ModCapabilities.ENGINE_AUDIO_ATC_CONFIGURE)
                return LuaValue.varargsOf(arrayOf(LuaValue.FALSE, LuaValue.valueOf("not implemented")))
            }
        })

        table.set("setATCEnabled", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireEngineCapability(ModCapabilities.ENGINE_AUDIO_ATC_CONFIGURE)
                return LuaValue.varargsOf(arrayOf(LuaValue.FALSE, LuaValue.valueOf("not implemented")))
            }
        })

        table.set("setVoiceBudget", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireEngineCapability(ModCapabilities.ENGINE_AUDIO_VOICE_BUDGET_CONFIGURE)
                val requested = if (arg.istable()) {
                    arg.checktable().get("maxVoices").checkint()
                } else {
                    arg.checkint()
                }
                val updated = audioManager.setVoiceBudget(requested)
                val out = LuaTable()
                out.set("maxVoices", LuaValue.valueOf(updated.maxVoices))
                out.set("hardwareMaxVoices", LuaValue.valueOf(updated.hardwareMaxVoices))
                return out
            }
        })

        table.set("setMixerConfiguration", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireEngineCapability(ModCapabilities.ENGINE_AUDIO_MIXER_CONFIGURE)
                val tbl = arg.checktable()
                val channels = if (!tbl.get("channels").isnil()) tbl.get("channels").checkint() else null
                val softClip = if (!tbl.get("softClip").isnil()) tbl.get("softClip").checkboolean() else null
                val updated = audioManager.setMixerConfiguration(channels = channels, softClip = softClip)
                val out = LuaTable()
                out.set("sampleRate", LuaValue.valueOf(updated.sampleRate))
                out.set("framesPerBuffer", LuaValue.valueOf(updated.framesPerBuffer))
                out.set("channels", LuaValue.valueOf(updated.channels))
                out.set("bufferCount", LuaValue.valueOf(updated.bufferCount))
                out.set("softClip", LuaValue.valueOf(updated.softClip))
                return out
            }
        })

        // Tier 2 (override) — stubs in 033
        table.set("setATCOverride", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireEngineCapability(ModCapabilities.ENGINE_AUDIO_ATC_OVERRIDE)
                return LuaValue.varargsOf(arrayOf(LuaValue.FALSE, LuaValue.valueOf("not implemented")))
            }
        })

        table.set("clearATCOverride", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireEngineCapability(ModCapabilities.ENGINE_AUDIO_ATC_OVERRIDE)
                return LuaValue.varargsOf(arrayOf(LuaValue.FALSE, LuaValue.valueOf("not implemented")))
            }
        })

        // Tier 3 (extend) — stub in 033
        table.set("registerMixerExtension", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireEngineCapability(ModCapabilities.ENGINE_AUDIO_MIXER_EXTENSION)
                return LuaValue.varargsOf(arrayOf(LuaValue.FALSE, LuaValue.valueOf("not implemented")))
            }
        })

        return table
    }

    private fun handleToLuaTable(handle: SoundHandle): LuaTable {
        val out = LuaTable()
        out.set("id", LuaValue.valueOf(handle.id.toDouble()))
        out.set("ownerModId", LuaValue.valueOf(handle.ownerModId))
        return out
    }

    private fun parseHandle(arg: LuaValue): SoundHandle {
        return when {
            arg.istable() -> {
                val tbl = arg.checktable()
                val idVal = tbl.get("id")
                if (!idVal.isnumber()) {
                    throw LuaError("Invalid SoundHandle table: numeric 'id' required.")
                }
                val id = idVal.tolong()
                val owner = tbl.get("ownerModId").optjstring("")
                SoundHandle(id = id, ownerModId = owner)
            }
            arg.isnumber() -> SoundHandle(id = arg.tolong(), ownerModId = "")
            else -> throw LuaError("Expected SoundHandle.")
        }
    }

    private fun voiceListToLuaTable(voices: List<VoiceSnapshot>, includeModId: Boolean): LuaTable {
        val out = LuaTable()
        for ((idx, v) in voices.withIndex()) {
            val row = LuaTable()
            row.set("handle", handleToLuaTable(v.handle))
            row.set("soundId", LuaValue.valueOf(v.soundId))
            val pos = v.position
            if (pos != null) {
                val pTbl = LuaTable()
                pTbl.set("x", LuaValue.valueOf(pos.x))
                pTbl.set("y", LuaValue.valueOf(pos.y))
                pTbl.set("z", LuaValue.valueOf(pos.z))
                row.set("position", pTbl)
            } else {
                row.set("position", LuaValue.NIL)
            }
            row.set("volume", LuaValue.valueOf(v.volume.toDouble()))
            if (includeModId) {
                row.set("modId", LuaValue.valueOf(v.handle.ownerModId))
            }
            out.set(idx + 1, row)
        }
        return out
    }

    private fun checkFiniteDouble(v: LuaValue, field: String): Double {
        val d = v.checkdouble()
        if (!d.isFinite()) throw LuaError("Invalid non-finite '$field' in audio API.")
        return d
    }

    private fun checkFiniteFloat(v: LuaValue, field: String): Float {
        return checkFiniteDouble(v, field).toFloat()
    }

    private fun optFiniteFloat(v: LuaValue, default: Float, field: String): Float {
        if (v.isnil()) return default
        return checkFiniteFloat(v, field)
    }
}
