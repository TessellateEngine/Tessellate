package com.nitrous.tessellate.audio

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Execution granularity for a registered Tier 3 audio mixer extension (TDD-033.5 Part E2).
 */
enum class MixerExtensionMode(val wireName: String) {
    /** Default: executes once per mixed audio block (100 blocks/sec at 48 kHz / 480 samples). */
    PER_BLOCK("block"),

    /** Upper Humiliation: executes once per sample frame. Requires `audio.pleaseNitrousINeedPerSampleLuaIBeg`. */
    PER_SAMPLE("sample");

    companion object {
        fun fromWireName(raw: String?): MixerExtensionMode? {
            if (raw.isNullOrBlank()) return PER_BLOCK
            return when (raw.trim().lowercase()) {
                "block", "per_block", "perblock" -> PER_BLOCK
                "sample", "per_sample", "persample" -> PER_SAMPLE
                else -> null
            }
        }
    }
}

/**
 * Point-in-time snapshot of a registered mixer extension for Tier 0/3 inspection.
 */
data class MixerExtensionSnapshot(
    val id: String,
    val ownerModId: String,
    val mode: MixerExtensionMode,
    val instructionBudget: Int,
    val moreAudioBudgetGrants: Int,
    val enabled: Boolean,
    val disabledReason: String?,
    val blocksProcessed: Long,
    val samplesProcessed: Long,
    val stateKeys: List<String>
)

/**
 * Exception raised when a mixer extension exhausts its Lua instruction budget.
 */
class MixerExtensionBudgetExceededException(
    message: String = MixerExtensionRegistry.EXACT_BUDGET_EXCEEDED_LOG
) : RuntimeException(message)

/**
 * Engine-side callback interface implemented by the LuaKT mixer extension bridge.
 *
 * Strictly executes on the mixer processing thread inside [AudioMixer.mixNextBlock],
 * **NEVER** inside `OboeCallback`.
 */
interface MixerExtensionProcessor {
    /**
     * Processes one prepared interleaved PCM block in place.
     * Implementations must enforce the extension's per-block or per-sample instruction budget.
     */
    fun processBlock(
        buffer: FloatArray,
        frameCount: Int,
        channels: Int,
        sampleRate: Int,
        mode: MixerExtensionMode,
        instructionBudget: Int
    )

    /** Returns live state keys declared in the extension's explicit state table (Appendix A4). */
    fun getStateKeys(): List<String> = emptyList()
}

/**
 * Live entry tracked inside [MixerExtensionRegistry].
 */
class RegisteredMixerExtension(
    val id: String,
    val ownerModId: String,
    val mode: MixerExtensionMode,
    val moreAudioBudgetGrants: Int,
    val instructionBudget: Int,
    val processor: MixerExtensionProcessor
) {
    private val enabledFlag = AtomicBoolean(true)

    @Volatile
    var disabledReason: String? = null
        private set

    private val blocksProcessed = AtomicLong(0L)
    private val samplesProcessed = AtomicLong(0L)

    fun isEnabled(): Boolean = enabledFlag.get()

    fun disableAfterCurrentBlock(reason: String) {
        if (enabledFlag.compareAndSet(true, false)) {
            disabledReason = reason
        }
    }

    internal fun recordBlockProcessed(frameCount: Int) {
        blocksProcessed.incrementAndGet()
        samplesProcessed.addAndGet(frameCount.toLong())
    }

    fun snapshot(): MixerExtensionSnapshot = MixerExtensionSnapshot(
        id = id,
        ownerModId = ownerModId,
        mode = mode,
        instructionBudget = instructionBudget,
        moreAudioBudgetGrants = moreAudioBudgetGrants,
        enabled = enabledFlag.get(),
        disabledReason = disabledReason,
        blocksProcessed = blocksProcessed.get(),
        samplesProcessed = samplesProcessed.get(),
        stateKeys = processor.getStateKeys()
    )
}

/**
 * Manages Tier 3 audio mixer extensions strictly inside the mixer processing stage (`:core`).
 *
 * Contract guarantees (TDD-033.5 Part E2):
 * - Per-block default budget = `500` instructions per block (100 blocks/sec at 48 kHz / 480 samples).
 * - Per-sample budget = `500` instructions per sample (requires Upper Humiliation permission).
 * - `audio.moreAudioBudget` stacking: `+1500` per separately approved grant, capped at `10_000`.
 * - Any budget overrun or runtime exception disables the offending extension **after** the current block
 *   without affecting the mixer or Oboe callback.
 * - Logs the exact message `"Hey mod dev, you NEED to use audio.moreAudioBudget."` on budget failure.
 */
class MixerExtensionRegistry(
    @Volatile var logSink: ((modId: String, extensionId: String, message: String) -> Unit)? = null
) {
    private val extensions = CopyOnWriteArrayList<RegisteredMixerExtension>()
    private val capturedLogs = CopyOnWriteArrayList<String>()

    fun register(
        id: String,
        ownerModId: String,
        mode: MixerExtensionMode,
        moreAudioBudgetGrants: Int,
        processor: MixerExtensionProcessor
    ): RegisteredMixerExtension {
        val cleanId = id.trim().ifEmpty { "${ownerModId}:ext_${System.nanoTime()}" }
        extensions.removeAll { it.id == cleanId && it.ownerModId == ownerModId }
        val budget = computeInstructionBudget(moreAudioBudgetGrants)
        val entry = RegisteredMixerExtension(
            id = cleanId,
            ownerModId = ownerModId,
            mode = mode,
            moreAudioBudgetGrants = moreAudioBudgetGrants.coerceAtLeast(0),
            instructionBudget = budget,
            processor = processor
        )
        extensions.add(entry)
        return entry
    }

    fun unregister(id: String, ownerModId: String): Boolean {
        return extensions.removeAll { it.id == id && it.ownerModId == ownerModId }
    }

    fun unregisterAllForMod(ownerModId: String): Int {
        val before = extensions.size
        extensions.removeAll { it.ownerModId == ownerModId }
        return before - extensions.size
    }

    fun clear() {
        extensions.clear()
        capturedLogs.clear()
    }

    fun getExtension(id: String): RegisteredMixerExtension? =
        extensions.firstOrNull { it.id == id }

    fun getSnapshots(): List<MixerExtensionSnapshot> =
        extensions.map { it.snapshot() }

    fun getCapturedLogs(): List<String> = capturedLogs.toList()

    fun hasEnabledExtensions(): Boolean = extensions.any { it.isEnabled() }

    /**
     * Runs all enabled mixer extensions sequentially on the prepared PCM block.
     * Must only be called from `AudioMixer.mixNextBlock` (never from `OboeCallback`).
     */
    fun processBlock(
        buffer: FloatArray,
        frameCount: Int,
        channels: Int,
        sampleRate: Int
    ) {
        if (extensions.isEmpty() || frameCount <= 0 || channels <= 0) return
        for (i in 0 until extensions.size) {
            val ext = extensions[i]
            if (!ext.isEnabled()) continue
            var pendingDisableReason: String? = null
            try {
                ext.processor.processBlock(
                    buffer = buffer,
                    frameCount = frameCount,
                    channels = channels,
                    sampleRate = sampleRate,
                    mode = ext.mode,
                    instructionBudget = ext.instructionBudget
                )
            } catch (budgetErr: MixerExtensionBudgetExceededException) {
                pendingDisableReason = EXACT_BUDGET_EXCEEDED_LOG
                emitLog(ext.ownerModId, ext.id, EXACT_BUDGET_EXCEEDED_LOG)
            } catch (t: Throwable) {
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                val isBudget = msg.contains("budget", ignoreCase = true) ||
                    msg.contains("Execution budget exceeded", ignoreCase = true)
                if (isBudget) {
                    pendingDisableReason = EXACT_BUDGET_EXCEEDED_LOG
                    emitLog(ext.ownerModId, ext.id, EXACT_BUDGET_EXCEEDED_LOG)
                } else {
                    pendingDisableReason = "Extension error: $msg"
                    emitLog(ext.ownerModId, ext.id, pendingDisableReason)
                }
            } finally {
                ext.recordBlockProcessed(frameCount)
                // Always disable AFTER the current block completes
                if (pendingDisableReason != null) {
                    ext.disableAfterCurrentBlock(pendingDisableReason)
                }
            }
        }
    }

    private fun emitLog(modId: String, extensionId: String, message: String) {
        capturedLogs.add(message)
        logSink?.invoke(modId, extensionId, message)
    }

    companion object {
        const val BASE_INSTRUCTION_BUDGET = 500
        const val BUDGET_INCREMENT_PER_GRANT = 1500
        const val MAX_INSTRUCTION_BUDGET = 10_000
        const val EXACT_BUDGET_EXCEEDED_LOG = "Hey mod dev, you NEED to use audio.moreAudioBudget."

        /**
         * Locked Appendix A5 formula:
         * `500` base + `1500` per separately approved `audio.moreAudioBudget` grant, capped at `10_000`.
         */
        fun computeInstructionBudget(moreAudioBudgetGrants: Int): Int {
            val grants = moreAudioBudgetGrants.coerceAtLeast(0)
            return (BASE_INSTRUCTION_BUDGET + grants * BUDGET_INCREMENT_PER_GRANT)
                .coerceAtMost(MAX_INSTRUCTION_BUDGET)
        }
    }
}
