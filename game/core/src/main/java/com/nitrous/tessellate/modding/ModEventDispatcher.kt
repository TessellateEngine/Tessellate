package com.nitrous.tessellate.modding

import org.luaj.vm2.LuaFunction
import org.luaj.vm2.LuaValue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Opt-in, bounded event dispatcher for TDD-035.3 §2, §5, and §8.
 *
 * Guarantees zero per-tick/per-block overhead when no mod has subscribed:
 * each hot path checks a lock-free `AtomicInteger` subscriber count before allocating
 * any Lua values or invoking callbacks.
 */
class ModEventDispatcher {

    data class BlockChangedSubscription(
        val modId: String,
        val callback: LuaFunction,
        val blockRadius: Int?,
        val chunkRadius: Int?,
        val originProvider: () -> Triple<Double, Double, Double>
    )

    data class ModCallback(
        val modId: String,
        val callback: LuaFunction
    )

    private val blockChangedSubs = CopyOnWriteArrayList<BlockChangedSubscription>()
    private val chunkLoadedSubs = CopyOnWriteArrayList<ModCallback>()
    private val chunkUnloadedSubs = CopyOnWriteArrayList<ModCallback>()
    private val playerMoveSubs = CopyOnWriteArrayList<ModCallback>()
    private val playerDamageSubs = CopyOnWriteArrayList<ModCallback>()
    private val settingsChangeSubs = CopyOnWriteArrayList<ModCallback>()
    private val settingsStrikeSubs = CopyOnWriteArrayList<ModCallback>()
    private val settingsUnstrikeSubs = CopyOnWriteArrayList<ModCallback>()
    private val settingsRegisterSubs = CopyOnWriteArrayList<ModCallback>()
    private val contentRegisteredSubs = CopyOnWriteArrayList<ModCallback>()
    private val attributeChangedSubs = CopyOnWriteArrayList<Pair<String?, ModCallback>>() // key filter (lowercase) or null for all
    private val chunkGeneratedSubs = CopyOnWriteArrayList<ModCallback>()
    private val lodUpdatedSubs = CopyOnWriteArrayList<ModCallback>()
    private val lodInvalidatedSubs = CopyOnWriteArrayList<ModCallback>()
    private val islandChangedSubs = CopyOnWriteArrayList<ModCallback>()
    private val consentChangedSubs = CopyOnWriteArrayList<ModCallback>()
    private val voiceTierChangedSubs = CopyOnWriteArrayList<ModCallback>()
    private val atcCullSubs = CopyOnWriteArrayList<ModCallback>()
    private val unloadSubs = ConcurrentHashMap<String, CopyOnWriteArrayList<LuaFunction>>()
    private val reloadSubs = ConcurrentHashMap<String, CopyOnWriteArrayList<LuaFunction>>()
    private val resolveSubs = ConcurrentHashMap<String, CopyOnWriteArrayList<LuaFunction>>()

    private val blockChangedCount = AtomicInteger(0)
    private val chunkLoadedCount = AtomicInteger(0)
    private val chunkUnloadedCount = AtomicInteger(0)
    private val playerMoveCount = AtomicInteger(0)
    private val settingsChangeCount = AtomicInteger(0)
    private val settingsStrikeCount = AtomicInteger(0)
    private val settingsUnstrikeCount = AtomicInteger(0)
    private val settingsRegisterCount = AtomicInteger(0)
    private val contentRegisteredCount = AtomicInteger(0)
    private val attributeChangedCount = AtomicInteger(0)
    private val chunkGeneratedCount = AtomicInteger(0)
    private val lodUpdatedCount = AtomicInteger(0)
    private val lodInvalidatedCount = AtomicInteger(0)
    private val islandChangedCount = AtomicInteger(0)
    private val consentChangedCount = AtomicInteger(0)
    private val voiceTierChangedCount = AtomicInteger(0)
    private val atcCullCount = AtomicInteger(0)

    val hasBlockChangedSubscribers: Boolean get() = blockChangedCount.get() > 0
    val hasChunkLoadedSubscribers: Boolean get() = chunkLoadedCount.get() > 0
    val hasChunkUnloadedSubscribers: Boolean get() = chunkUnloadedCount.get() > 0
    val hasPlayerMoveSubscribers: Boolean get() = playerMoveCount.get() > 0
    val hasChunkGeneratedSubscribers: Boolean get() = chunkGeneratedCount.get() > 0
    val hasLodUpdatedSubscribers: Boolean get() = lodUpdatedCount.get() > 0
    val hasLodInvalidatedSubscribers: Boolean get() = lodInvalidatedCount.get() > 0
    val hasAttributeChangedSubscribers: Boolean get() = attributeChangedCount.get() > 0
    val hasVoiceTierChangedSubscribers: Boolean get() = voiceTierChangedCount.get() > 0
    val hasAtcCullSubscribers: Boolean get() = atcCullCount.get() > 0

    fun registerBlockChanged(sub: BlockChangedSubscription): Boolean {
        if (blockChangedSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        blockChangedSubs.add(sub)
        blockChangedCount.incrementAndGet()
        return true
    }

    fun registerChunkLoaded(modId: String, cb: LuaFunction): Boolean {
        if (chunkLoadedSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        chunkLoadedSubs.add(ModCallback(modId, cb))
        chunkLoadedCount.incrementAndGet()
        return true
    }

    fun registerChunkUnloaded(modId: String, cb: LuaFunction): Boolean {
        if (chunkUnloadedSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        chunkUnloadedSubs.add(ModCallback(modId, cb))
        chunkUnloadedCount.incrementAndGet()
        return true
    }

    fun registerPlayerMove(modId: String, cb: LuaFunction): Boolean {
        if (playerMoveSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        playerMoveSubs.add(ModCallback(modId, cb))
        playerMoveCount.incrementAndGet()
        return true
    }

    fun registerPlayerDamage(modId: String, cb: LuaFunction): Boolean {
        if (playerDamageSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        playerDamageSubs.add(ModCallback(modId, cb))
        return true
    }

    fun registerSettingsChange(modId: String, cb: LuaFunction): Boolean {
        if (settingsChangeSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        settingsChangeSubs.add(ModCallback(modId, cb))
        settingsChangeCount.incrementAndGet()
        return true
    }

    fun registerSettingsStrike(modId: String, cb: LuaFunction): Boolean {
        if (settingsStrikeSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        settingsStrikeSubs.add(ModCallback(modId, cb))
        settingsStrikeCount.incrementAndGet()
        return true
    }

    fun registerSettingsUnstrike(modId: String, cb: LuaFunction): Boolean {
        if (settingsUnstrikeSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        settingsUnstrikeSubs.add(ModCallback(modId, cb))
        settingsUnstrikeCount.incrementAndGet()
        return true
    }

    fun registerSettingsRegister(modId: String, cb: LuaFunction): Boolean {
        if (settingsRegisterSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        settingsRegisterSubs.add(ModCallback(modId, cb))
        settingsRegisterCount.incrementAndGet()
        return true
    }

    fun registerContentRegistered(modId: String, cb: LuaFunction): Boolean {
        if (contentRegisteredSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        contentRegisteredSubs.add(ModCallback(modId, cb))
        contentRegisteredCount.incrementAndGet()
        return true
    }

    fun registerAttributeChanged(modId: String, keyFilter: String?, cb: LuaFunction): Boolean {
        if (attributeChangedSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        attributeChangedSubs.add(keyFilter?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } to ModCallback(modId, cb))
        attributeChangedCount.incrementAndGet()
        return true
    }

    fun registerChunkGenerated(modId: String, cb: LuaFunction): Boolean {
        if (chunkGeneratedSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        chunkGeneratedSubs.add(ModCallback(modId, cb))
        chunkGeneratedCount.incrementAndGet()
        return true
    }

    fun registerLodUpdated(modId: String, cb: LuaFunction): Boolean {
        if (lodUpdatedSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        lodUpdatedSubs.add(ModCallback(modId, cb))
        lodUpdatedCount.incrementAndGet()
        return true
    }

    fun registerLodInvalidated(modId: String, cb: LuaFunction): Boolean {
        if (lodInvalidatedSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        lodInvalidatedSubs.add(ModCallback(modId, cb))
        lodInvalidatedCount.incrementAndGet()
        return true
    }

    fun registerIslandChanged(modId: String, cb: LuaFunction): Boolean {
        if (islandChangedSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        islandChangedSubs.add(ModCallback(modId, cb))
        islandChangedCount.incrementAndGet()
        return true
    }

    fun registerConsentChanged(modId: String, cb: LuaFunction): Boolean {
        if (consentChangedSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        consentChangedSubs.add(ModCallback(modId, cb))
        consentChangedCount.incrementAndGet()
        return true
    }

    fun registerVoiceTierChanged(modId: String, cb: LuaFunction): Boolean {
        if (voiceTierChangedSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        voiceTierChangedSubs.add(ModCallback(modId, cb))
        voiceTierChangedCount.incrementAndGet()
        return true
    }

    fun registerAtcCull(modId: String, cb: LuaFunction): Boolean {
        if (atcCullSubs.size >= MAX_SUBSCRIBERS_PER_EVENT) return false
        atcCullSubs.add(ModCallback(modId, cb))
        atcCullCount.incrementAndGet()
        return true
    }

    fun registerOnUnload(modId: String, cb: LuaFunction): Boolean {
        val list = unloadSubs.getOrPut(modId) { CopyOnWriteArrayList() }
        if (list.size >= MAX_LIFECYCLE_PER_MOD) return false
        list.add(cb)
        return true
    }

    fun registerOnReload(modId: String, cb: LuaFunction): Boolean {
        val list = reloadSubs.getOrPut(modId) { CopyOnWriteArrayList() }
        if (list.size >= MAX_LIFECYCLE_PER_MOD) return false
        list.add(cb)
        return true
    }

    fun registerOnResolve(modId: String, cb: LuaFunction): Boolean {
        val list = resolveSubs.getOrPut(modId) { CopyOnWriteArrayList() }
        if (list.size >= MAX_LIFECYCLE_PER_MOD) return false
        list.add(cb)
        return true
    }

    fun fireBlockChanged(
        x: Long,
        y: Long,
        z: Long,
        oldId: String,
        newId: String,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (blockChangedCount.get() == 0) return
        val blockCx = x shr 4
        val blockCz = z shr 4
        for (sub in blockChangedSubs) {
            val (ox, oy, oz) = sub.originProvider()
            val inRange = if (sub.blockRadius != null) {
                val r = sub.blockRadius.toDouble()
                val dx = x - ox
                val dy = y - oy
                val dz = z - oz
                (dx * dx + dy * dy + dz * dz) <= (r * r)
            } else {
                val cr = (sub.chunkRadius ?: 0).toLong()
                val originCx = ox.toLong() shr 4
                val originCz = oz.toLong() shr 4
                kotlin.math.abs(blockCx - originCx) <= cr && kotlin.math.abs(blockCz - originCz) <= cr
            }
            if (!inRange) continue
            invoker(
                sub.modId,
                sub.callback,
                arrayOf(
                    LuaValue.valueOf(x.toDouble()),
                    LuaValue.valueOf(y.toDouble()),
                    LuaValue.valueOf(z.toDouble()),
                    LuaValue.valueOf(oldId),
                    LuaValue.valueOf(newId)
                )
            )
        }
    }

    fun fireChunkLoaded(
        cx: Long,
        cz: Long,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (chunkLoadedCount.get() == 0) return
        val args = arrayOf<LuaValue>(LuaValue.valueOf(cx.toDouble()), LuaValue.valueOf(cz.toDouble()))
        for (sub in chunkLoadedSubs) {
            invoker(sub.modId, sub.callback, args)
        }
    }

    fun fireChunkUnloaded(
        cx: Long,
        cz: Long,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (chunkUnloadedCount.get() == 0) return
        val args = arrayOf<LuaValue>(LuaValue.valueOf(cx.toDouble()), LuaValue.valueOf(cz.toDouble()))
        for (sub in chunkUnloadedSubs) {
            invoker(sub.modId, sub.callback, args)
        }
    }

    fun firePlayerMove(
        x: Double,
        y: Double,
        z: Double,
        yaw: Double,
        pitch: Double,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (playerMoveCount.get() == 0) return
        val args = arrayOf<LuaValue>(
            LuaValue.valueOf(x),
            LuaValue.valueOf(y),
            LuaValue.valueOf(z),
            LuaValue.valueOf(yaw),
            LuaValue.valueOf(pitch)
        )
        for (sub in playerMoveSubs) {
            invoker(sub.modId, sub.callback, args)
        }
    }

    fun fireSettingsChange(
        settingId: String,
        newValue: LuaValue,
        source: String,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (settingsChangeCount.get() == 0) return
        val args = arrayOf<LuaValue>(LuaValue.valueOf(settingId), newValue, LuaValue.valueOf(source))
        for (sub in settingsChangeSubs) {
            invoker(sub.modId, sub.callback, args)
        }
    }

    fun fireSettingsStrike(
        targetType: String,
        targetId: String,
        actorModId: String,
        reason: String?,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (settingsStrikeCount.get() == 0) return
        val args = arrayOf<LuaValue>(
            LuaValue.valueOf(targetType),
            LuaValue.valueOf(targetId),
            LuaValue.valueOf(actorModId),
            if (reason != null) LuaValue.valueOf(reason) else LuaValue.NIL
        )
        for (sub in settingsStrikeSubs) {
            invoker(sub.modId, sub.callback, args)
        }
    }

    fun fireSettingsUnstrike(
        targetType: String,
        targetId: String,
        actorModId: String,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (settingsUnstrikeCount.get() == 0) return
        val args = arrayOf<LuaValue>(
            LuaValue.valueOf(targetType),
            LuaValue.valueOf(targetId),
            LuaValue.valueOf(actorModId)
        )
        for (sub in settingsUnstrikeSubs) {
            invoker(sub.modId, sub.callback, args)
        }
    }

    fun fireSettingsRegister(
        settingId: String,
        ownerModId: String,
        categoryId: String,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (settingsRegisterCount.get() == 0) return
        val args = arrayOf<LuaValue>(
            LuaValue.valueOf(settingId),
            LuaValue.valueOf(ownerModId),
            LuaValue.valueOf(categoryId)
        )
        for (sub in settingsRegisterSubs) {
            invoker(sub.modId, sub.callback, args)
        }
    }

    fun fireOnUnload(modId: String, invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit) {
        val list = unloadSubs[modId] ?: return
        for (cb in list) {
            invoker(modId, cb, emptyArray())
        }
    }

    fun fireOnReload(modId: String, invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit) {
        val list = reloadSubs[modId] ?: return
        for (cb in list) {
            invoker(modId, cb, emptyArray())
        }
    }

    fun fireOnResolve(modId: String, invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit) {
        val list = resolveSubs[modId] ?: return
        for (cb in list) {
            invoker(modId, cb, emptyArray())
        }
    }

    fun fireContentRegistered(
        id: String,
        type: String,
        namespacedId: String,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (contentRegisteredCount.get() == 0) return
        val tbl = org.luaj.vm2.LuaTable().apply {
            set("id", LuaValue.valueOf(id))
            set("type", LuaValue.valueOf(type))
            set("namespacedId", LuaValue.valueOf(namespacedId))
        }
        val args = arrayOf<LuaValue>(tbl)
        for (sub in contentRegisteredSubs) {
            invoker(sub.modId, sub.callback, args)
        }
    }

    fun fireAttributeChanged(
        key: String,
        oldValue: Float,
        newValue: Float,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (attributeChangedCount.get() == 0) return
        val normKey = key.trim().lowercase()
        val args = arrayOf<LuaValue>(
            LuaValue.valueOf(key),
            LuaValue.valueOf(oldValue.toDouble()),
            LuaValue.valueOf(newValue.toDouble())
        )
        for ((filter, sub) in attributeChangedSubs) {
            if (filter != null && filter != normKey && !normKey.endsWith(":$filter")) continue
            invoker(sub.modId, sub.callback, args)
        }
    }

    fun fireChunkGenerated(
        cx: Long,
        cz: Long,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (chunkGeneratedCount.get() == 0) return
        val args = arrayOf<LuaValue>(LuaValue.valueOf(cx.toDouble()), LuaValue.valueOf(cz.toDouble()))
        for (sub in chunkGeneratedSubs) {
            invoker(sub.modId, sub.callback, args)
        }
    }

    fun fireLodUpdated(
        cx: Int,
        cz: Int,
        rev: Long,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (lodUpdatedCount.get() == 0) return
        val args = arrayOf<LuaValue>(
            LuaValue.valueOf(cx),
            LuaValue.valueOf(cz),
            LuaValue.valueOf(rev.toDouble())
        )
        for (sub in lodUpdatedSubs) {
            invoker(sub.modId, sub.callback, args)
        }
    }

    fun fireLodInvalidated(
        cx: Int,
        cz: Int,
        rev: Long,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (lodInvalidatedCount.get() == 0) return
        val args = arrayOf<LuaValue>(
            LuaValue.valueOf(cx),
            LuaValue.valueOf(cz),
            LuaValue.valueOf(rev.toDouble())
        )
        for (sub in lodInvalidatedSubs) {
            invoker(sub.modId, sub.callback, args)
        }
    }

    fun fireIslandChanged(
        islandId: String,
        eventKind: String,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (islandChangedCount.get() == 0) return
        val args = arrayOf<LuaValue>(LuaValue.valueOf(islandId), LuaValue.valueOf(eventKind))
        for (sub in islandChangedSubs) {
            invoker(sub.modId, sub.callback, args)
        }
    }

    fun fireConsentChanged(
        targetModId: String,
        capability: String,
        granted: Boolean,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (consentChangedCount.get() == 0) return
        val args = arrayOf<LuaValue>(
            LuaValue.valueOf(targetModId),
            LuaValue.valueOf(capability),
            LuaValue.valueOf(granted)
        )
        for (sub in consentChangedSubs) {
            if (sub.modId.equals(targetModId, ignoreCase = true)) {
                invoker(sub.modId, sub.callback, args)
            }
        }
    }

    fun fireVoiceTierChanged(
        oldTier: Int,
        newTier: Int,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (voiceTierChangedCount.get() == 0) return
        val payload = org.luaj.vm2.LuaTable().apply {
            set("oldTier", LuaValue.valueOf(oldTier))
            set("newTier", LuaValue.valueOf(newTier))
        }
        val args = arrayOf<LuaValue>(payload)
        for (sub in voiceTierChangedSubs) {
            invoker(sub.modId, sub.callback, args)
        }
    }

    fun fireAtcCull(
        voiceHandleId: Long,
        reason: String,
        invoker: (modId: String, cb: LuaFunction, args: Array<LuaValue>) -> Unit
    ) {
        if (atcCullCount.get() == 0) return
        val payload = org.luaj.vm2.LuaTable().apply {
            set("voice", LuaValue.valueOf(voiceHandleId.toDouble()))
            set("reason", LuaValue.valueOf(reason))
        }
        val args = arrayOf<LuaValue>(payload)
        for (sub in atcCullSubs) {
            invoker(sub.modId, sub.callback, args)
        }
    }

    fun removeMod(modId: String) {
        val removedBc = blockChangedSubs.removeAll { it.modId == modId }
        if (removedBc) blockChangedCount.set(blockChangedSubs.size)
        val removedCl = chunkLoadedSubs.removeAll { it.modId == modId }
        if (removedCl) chunkLoadedCount.set(chunkLoadedSubs.size)
        val removedCu = chunkUnloadedSubs.removeAll { it.modId == modId }
        if (removedCu) chunkUnloadedCount.set(chunkUnloadedSubs.size)
        val removedPm = playerMoveSubs.removeAll { it.modId == modId }
        if (removedPm) playerMoveCount.set(playerMoveSubs.size)
        playerDamageSubs.removeAll { it.modId == modId }
        val removedSc = settingsChangeSubs.removeAll { it.modId == modId }
        if (removedSc) settingsChangeCount.set(settingsChangeSubs.size)
        val removedSs = settingsStrikeSubs.removeAll { it.modId == modId }
        if (removedSs) settingsStrikeCount.set(settingsStrikeSubs.size)
        val removedSu = settingsUnstrikeSubs.removeAll { it.modId == modId }
        if (removedSu) settingsUnstrikeCount.set(settingsUnstrikeSubs.size)
        val removedSr = settingsRegisterSubs.removeAll { it.modId == modId }
        if (removedSr) settingsRegisterCount.set(settingsRegisterSubs.size)
        if (contentRegisteredSubs.removeAll { it.modId == modId }) contentRegisteredCount.set(contentRegisteredSubs.size)
        if (attributeChangedSubs.removeAll { it.second.modId == modId }) attributeChangedCount.set(attributeChangedSubs.size)
        if (chunkGeneratedSubs.removeAll { it.modId == modId }) chunkGeneratedCount.set(chunkGeneratedSubs.size)
        if (lodUpdatedSubs.removeAll { it.modId == modId }) lodUpdatedCount.set(lodUpdatedSubs.size)
        if (lodInvalidatedSubs.removeAll { it.modId == modId }) lodInvalidatedCount.set(lodInvalidatedSubs.size)
        if (islandChangedSubs.removeAll { it.modId == modId }) islandChangedCount.set(islandChangedSubs.size)
        if (consentChangedSubs.removeAll { it.modId == modId }) consentChangedCount.set(consentChangedSubs.size)
        if (voiceTierChangedSubs.removeAll { it.modId == modId }) voiceTierChangedCount.set(voiceTierChangedSubs.size)
        if (atcCullSubs.removeAll { it.modId == modId }) atcCullCount.set(atcCullSubs.size)
        unloadSubs.remove(modId)
        reloadSubs.remove(modId)
        resolveSubs.remove(modId)
    }

    companion object {
        const val MAX_SUBSCRIBERS_PER_EVENT = 64
        const val MAX_LIFECYCLE_PER_MOD = 16
    }
}
