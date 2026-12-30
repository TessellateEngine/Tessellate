package com.nitrous.tessellate.modding

import com.nitrous.tessellate.audio.AtcOverrideMode
import com.nitrous.tessellate.audio.AudioManager
import com.nitrous.tessellate.audio.HandleOwnershipDeniedException
import com.nitrous.tessellate.audio.MixerExtensionBudgetExceededException
import com.nitrous.tessellate.audio.MixerExtensionMode
import com.nitrous.tessellate.audio.MixerExtensionProcessor
import com.nitrous.tessellate.audio.SoundCategory
import com.nitrous.tessellate.audio.SoundHandle
import com.nitrous.tessellate.audio.VoiceSnapshot
import com.nitrous.tessellate.math.Vec3
import org.luaj.vm2.BudgetExceededLuaError
import org.luaj.vm2.LuaClosure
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
        requireEngineCapability: (String) -> Unit,
        moreAudioBudgetGrantsProvider: () -> Int = {
            if (hasCapability(ModCapabilities.AUDIO_MORE_BUDGET)) 1 else 0
        },
        runBudgeted: (budget: Int, block: () -> LuaValue) -> LuaValue = { _, block -> block() }
    ): LuaTable {
        val table = LuaTable()

        // Part E1: Separate Lower Humiliation cross-mod permissions (do NOT imply each other)
        fun crossModAllowed(): Boolean = hasCapability(ModCapabilities.AUDIO_CROSS_MOD_DISFIGURE)
        fun canSeeOtherMods(): Boolean = hasCapability(ModCapabilities.AUDIO_CROSS_MOD_SEE)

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
                if (!canSeeOtherMods()) {
                    throw PermissionDeniedLuaError(
                        "Permission Denied: ${ModCapabilities.AUDIO_CROSS_MOD_SEE} required."
                    )
                }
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
                requireCapability(ModCapabilities.AUDIO_ATC_OBSERVE)
            }
        }

        // Tier 0 (observe — downgraded to Self, Normal in TDD-035.2 §2.1)
        table.set("getATCState", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(ModCapabilities.AUDIO_ATC_OBSERVE)
                val st = audioManager.getATCState()
                val out = LuaTable()
                out.set("enabled", LuaValue.valueOf(st.enabled))
                out.set("implemented", LuaValue.valueOf(st.implemented))
                out.set("status", LuaValue.valueOf(st.status))
                out.set("cullRatio", LuaValue.valueOf(st.cullRatio.toDouble()))
                out.set("restoreRatio", LuaValue.valueOf(st.restoreRatio.toDouble()))
                out.set("engineFloorEnabled", LuaValue.valueOf(st.engineFloorEnabled))
                out.set("engineFloorRatio", LuaValue.valueOf(st.engineFloorRatio.toDouble()))
                out.set("culledCount", LuaValue.valueOf(st.culledCount))
                out.set("protectedCount", LuaValue.valueOf(st.protectedCount))
                return out
            }
        })

        table.set("getATCThresholds", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(ModCapabilities.AUDIO_ATC_OBSERVE)
                val t = audioManager.getATCThresholds()
                val out = LuaTable()
                out.set("implemented", LuaValue.TRUE)
                out.set("cullRatio", LuaValue.valueOf(t.cullRatio.toDouble()))
                out.set("restoreRatio", LuaValue.valueOf(t.restoreRatio.toDouble()))
                out.set("engineFloorEnabled", LuaValue.valueOf(t.engineFloorEnabled))
                out.set("engineFloorRatio", LuaValue.valueOf(t.engineFloorRatio.toDouble()))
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
        table.set("setATCThresholds", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireEngineCapability(ModCapabilities.ENGINE_AUDIO_ATC_CONFIGURE)
                val tbl = arg.checktable()
                val cur = audioManager.getATCThresholds()
                val cull = if (!tbl.get("cullRatio").isnil()) optFiniteFloat(tbl.get("cullRatio"), cur.cullRatio, "cullRatio") else cur.cullRatio
                val restore = if (!tbl.get("restoreRatio").isnil()) optFiniteFloat(tbl.get("restoreRatio"), cur.restoreRatio, "restoreRatio") else cur.restoreRatio
                val floorEnabled = if (!tbl.get("engineFloorEnabled").isnil()) tbl.get("engineFloorEnabled").checkboolean() else cur.engineFloorEnabled
                val floorRatio = if (!tbl.get("engineFloorRatio").isnil()) optFiniteFloat(tbl.get("engineFloorRatio"), cur.engineFloorRatio, "engineFloorRatio") else cur.engineFloorRatio
                val updated = runOwnershipGuarded {
                    audioManager.setATCThresholds(
                        cullRatio = cull,
                        restoreRatio = restore,
                        engineFloorEnabled = floorEnabled,
                        engineFloorRatio = floorRatio,
                        hasGlobalDisablePermission = hasCapability(ModCapabilities.AUDIO_DISABLE_ATC_GLOBAL)
                    )
                }
                val out = LuaTable()
                out.set("cullRatio", LuaValue.valueOf(updated.cullRatio.toDouble()))
                out.set("restoreRatio", LuaValue.valueOf(updated.restoreRatio.toDouble()))
                out.set("engineFloorEnabled", LuaValue.valueOf(updated.engineFloorEnabled))
                out.set("engineFloorRatio", LuaValue.valueOf(updated.engineFloorRatio.toDouble()))
                return out
            }
        })

        // TDD-033.5 Part A3:
        // - audio.setATCEnabled(true) is ALWAYS allowed (safe operation).
        // - audio.setATCEnabled(false) requires Upper Humiliation permission strictly at this API boundary.
        table.set("setATCEnabled", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                val enabled = arg.checkboolean()
                val hasGlobalDisable = hasCapability(ModCapabilities.AUDIO_DISABLE_ATC_GLOBAL)
                val updated = runOwnershipGuarded {
                    audioManager.setATCEnabled(
                        enabled = enabled,
                        hasGlobalDisablePermission = hasGlobalDisable
                    )
                }
                return LuaValue.valueOf(updated)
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

        // Tier 2 (override):
        // - "protected" strictly requires `audio.nullifyATC`
        // - "force_cull" and "automatic" allowed with `engine.audio.atc.override` (or own voice w/ audio.nullifyATC)
        table.set("setATCOverride", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                val hasNullifyAtc = hasCapability(ModCapabilities.AUDIO_NULLIFY_ATC)
                val hasEnginePerm = hasCapability(ModCapabilities.ENGINE_AUDIO_ATC_OVERRIDE)
                if (!hasNullifyAtc && !hasEnginePerm) {
                    throw PermissionDeniedLuaError(
                        "Permission Denied: ${ModCapabilities.AUDIO_NULLIFY_ATC} or ${ModCapabilities.ENGINE_AUDIO_ATC_OVERRIDE} required."
                    )
                }
                val handle = parseHandle(arg1)
                val modeRaw = arg2.checkjstring()
                val mode = AtcOverrideMode.fromWireName(modeRaw)
                    ?: throw LuaError("Invalid ATC override mode '$modeRaw'. Expected 'automatic', 'protected', or 'force_cull'.")

                if (mode == AtcOverrideMode.PROTECTED && !hasNullifyAtc) {
                    throw PermissionDeniedLuaError(
                        "Permission Denied: ${ModCapabilities.AUDIO_NULLIFY_ATC} required for 'protected' ATC override."
                    )
                }
                if (mode != AtcOverrideMode.PROTECTED && !hasEnginePerm && !hasNullifyAtc) {
                    requireEngineCapability(ModCapabilities.ENGINE_AUDIO_ATC_OVERRIDE)
                }

                val ok = runOwnershipGuarded {
                    audioManager.setATCOverride(
                        handle = handle,
                        mode = mode,
                        callingModId = modId,
                        allowCrossMod = crossModAllowed() || hasEnginePerm
                    )
                }
                return LuaValue.valueOf(ok)
            }
        })

        table.set("clearATCOverride", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                val hasContentPerm = hasCapability(ModCapabilities.AUDIO_NULLIFY_ATC)
                val hasEnginePerm = hasCapability(ModCapabilities.ENGINE_AUDIO_ATC_OVERRIDE)
                if (!hasContentPerm && !hasEnginePerm) {
                    throw PermissionDeniedLuaError(
                        "Permission Denied: ${ModCapabilities.AUDIO_NULLIFY_ATC} required."
                    )
                }
                if (!hasContentPerm && hasEnginePerm) {
                    requireEngineCapability(ModCapabilities.ENGINE_AUDIO_ATC_OVERRIDE)
                }
                val handle = parseHandle(arg)
                val cleared = runOwnershipGuarded {
                    audioManager.clearATCOverride(
                        handle = handle,
                        callingModId = modId,
                        allowCrossMod = crossModAllowed() || hasEnginePerm
                    )
                }
                return LuaValue.valueOf(cleared)
            }
        })

        // Tier 3 (extend): MN-real per-block (default, 100 blocks/sec) & per-sample (Upper Humiliation)
        table.set("registerMixerExtension", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireEngineCapability(ModCapabilities.ENGINE_AUDIO_MIXER_EXTENSION)
                val extTable = args.checktable(1)
                val extId = extTable.get("id").optjstring("$modId:mixer_ext").trim()
                val rawMode = extTable.get("mode").optjstring("block")
                val mode = MixerExtensionMode.fromWireName(rawMode)
                    ?: throw LuaError("Invalid mixer extension mode '$rawMode'. Expected 'block' or 'sample'.")

                if (mode == MixerExtensionMode.PER_SAMPLE && !hasCapability(ModCapabilities.AUDIO_PER_SAMPLE_LUA)) {
                    throw PermissionDeniedLuaError(
                        "Permission Denied: ${ModCapabilities.AUDIO_PER_SAMPLE_LUA} required for per-sample Lua mixer extensions."
                    )
                }

                val processFn = extTable.get("process")
                if (!processFn.isfunction()) {
                    throw LuaError("audio.registerMixerExtension: 'process' function is required.")
                }

                // Appendix A4: explicit state table declared at creation and persisted live across blocks.
                // `state = nil` -> stateless (receives `nil` at runtime).
                val stateVal = extTable.get("state")
                val stateTable: LuaTable? = when {
                    stateVal.istable() -> stateVal.checktable()
                    stateVal.isnil() -> null
                    else -> throw LuaError("audio.registerMixerExtension: 'state' must be a table if provided.")
                }
                val runtimeStateArg: LuaValue = stateTable ?: LuaValue.NIL
                val expectsSelf = processFn is LuaClosure && processFn.p.numparams >= 6

                val grants = moreAudioBudgetGrantsProvider().coerceAtLeast(0)
                val bufferProxy = FloatArrayLuaUserdata(FloatArray(0), 0)

                val processor = object : MixerExtensionProcessor {
                    override fun processBlock(
                        buffer: FloatArray,
                        frameCount: Int,
                        channels: Int,
                        sampleRate: Int,
                        mode: MixerExtensionMode,
                        instructionBudget: Int
                    ) {
                        val totalSamples = (frameCount * channels).coerceAtMost(buffer.size)
                        bufferProxy.rebind(buffer, totalSamples)
                        val lvChannels = LuaValue.valueOf(channels)
                        val lvSampleRate = LuaValue.valueOf(sampleRate)
                        try {
                            if (mode == MixerExtensionMode.PER_BLOCK) {
                                val lvFrames = LuaValue.valueOf(frameCount)
                                val callArgs = if (expectsSelf) {
                                    arrayOf(extTable, bufferProxy, lvFrames, lvChannels, lvSampleRate, runtimeStateArg)
                                } else {
                                    arrayOf(bufferProxy, lvFrames, lvChannels, lvSampleRate, runtimeStateArg)
                                }
                                runBudgeted(instructionBudget) {
                                    processFn.invoke(LuaValue.varargsOf(callArgs)).arg1()
                                }
                            } else {
                                // Per-sample mode: 500 base (+ moreAudioBudget stack) instructions PER SAMPLE
                                for (i in 0 until totalSamples) {
                                    val lvSample = LuaValue.valueOf(buffer[i].toDouble())
                                    val lvIndex = LuaValue.valueOf(i + 1)
                                    val callArgs = if (expectsSelf) {
                                        arrayOf(extTable, lvSample, lvIndex, lvChannels, lvSampleRate, runtimeStateArg)
                                    } else {
                                        arrayOf(lvSample, lvIndex, lvChannels, lvSampleRate, runtimeStateArg)
                                    }
                                    val outVal = runBudgeted(instructionBudget) {
                                        processFn.invoke(LuaValue.varargsOf(callArgs)).arg1()
                                    }
                                    if (outVal.isnumber()) {
                                        val d = outVal.todouble()
                                        buffer[i] = if (d.isFinite()) d.toFloat() else 0.0f
                                    }
                                }
                            }
                        } catch (e: BudgetExceededLuaError) {
                            throw MixerExtensionBudgetExceededException()
                        }
                    }

                    override fun getStateKeys(): List<String> {
                        return stateTable?.keys()?.map { it.tojstring() }?.sorted() ?: emptyList()
                    }
                }

                val registered = audioManager.registerMixerExtension(
                    id = extId,
                    ownerModId = modId,
                    mode = mode,
                    moreAudioBudgetGrants = grants,
                    processor = processor
                )

                val out = LuaTable()
                out.set("ok", LuaValue.TRUE)
                out.set("id", LuaValue.valueOf(registered.id))
                out.set("mode", LuaValue.valueOf(registered.mode.wireName))
                out.set("instructionBudget", LuaValue.valueOf(registered.instructionBudget))
                out.set("state", runtimeStateArg)
                return out
            }
        })

        table.set("getMixerExtensions", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireEngineCapability(ModCapabilities.ENGINE_AUDIO_MIXER_EXTENSION)
                val out = LuaTable()
                val snaps = audioManager.getMixerExtensions()
                for ((idx, s) in snaps.withIndex()) {
                    val row = LuaTable()
                    row.set("id", LuaValue.valueOf(s.id))
                    row.set("modId", LuaValue.valueOf(s.ownerModId))
                    row.set("mode", LuaValue.valueOf(s.mode.wireName))
                    row.set("instructionBudget", LuaValue.valueOf(s.instructionBudget))
                    row.set("enabled", LuaValue.valueOf(s.enabled))
                    row.set("blocksProcessed", LuaValue.valueOf(s.blocksProcessed.toDouble()))
                    row.set("disabledReason", s.disabledReason?.let { LuaValue.valueOf(it) } ?: LuaValue.NIL)
                    val keysTbl = LuaTable()
                    for ((kIdx, k) in s.stateKeys.withIndex()) {
                        keysTbl.set(kIdx + 1, LuaValue.valueOf(k))
                    }
                    row.set("stateKeys", keysTbl)
                    out.set(idx + 1, row)
                }
                return out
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
            row.set("vOriginal", LuaValue.valueOf(v.volume.toDouble()))
            row.set("vEffective", LuaValue.valueOf(v.vEffective.toDouble()))
            row.set("distanceAttenuation", LuaValue.valueOf(v.distanceAttenuation.toDouble()))
            row.set("occlusionAttenuation", LuaValue.valueOf(v.occlusionAttenuation.toDouble()))
            row.set("pan", LuaValue.valueOf(v.stereoPan.toDouble()))
            row.set("reverbZone", LuaValue.valueOf(v.reverbZone.wireName))
            row.set("sampleRateTier", LuaValue.valueOf(v.sampleRateTier))
            row.set("sampleRateTierHz", LuaValue.valueOf(v.sampleRateTierHz))
            row.set("culled", LuaValue.valueOf(v.isCulledByAtc))
            row.set("atcOverride", LuaValue.valueOf(v.atcOverrideMode.wireName))
            row.set("boost", LuaValue.valueOf(v.boost.toDouble()))
            row.set("genre", LuaValue.valueOf(v.genre.wireName))
            row.set("importance", LuaValue.valueOf(v.importance.toDouble()))
            row.set("sumMixable", LuaValue.valueOf(v.sumMixable))
            row.set("voiceTier", LuaValue.valueOf(v.voiceTier.level))
            row.set("priority", LuaValue.valueOf(v.priorityScore.toDouble()))
            row.set("weightW", LuaValue.valueOf(v.weightW.toDouble()))
            row.set("sumMixed", LuaValue.valueOf(v.isSumMixed))
            row.set("sumMixGroupId", LuaValue.valueOf(v.sumMixGroupId.toDouble()))
            row.set("protectedPriority", LuaValue.valueOf(v.isProtectedPriority))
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
