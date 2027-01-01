package com.nitrous.tessellate.graphics

import java.nio.Buffer
import java.nio.ByteBuffer

/**
 * Single recorded draw call entry used for rendering smoke tests (TDD-036 §5).
 */
data class RecordedDrawCall(
    val passName: String,
    val drawOp: String,
    val mode: Int,
    val count: Int,
    val instanceCount: Int,
    val shaderProgram: Int
) {
    fun signatureKey(): String = "$passName|$drawOp|$mode|$count|$instanceCount|$shaderProgram"
}

/**
 * Deduplicated consecutive draw call entry formatted as `[N×] ...` (TDD-036 §5).
 */
data class DeduplicatedDrawCallEntry(
    val sample: RecordedDrawCall,
    val repeatCount: Int
) {
    fun formatLine(): String =
        "[${repeatCount}×] pass=${sample.passName} op=${sample.drawOp} mode=${sample.mode} " +
            "count=${sample.count} instances=${sample.instanceCount} shader=${sample.shaderProgram}"
}

/**
 * Lightweight, bounded draw-call smoke recorder & deduplicator (TDD-036 §5).
 * Deduplicates consecutive identical draw calls into `[N×]` summaries so a missing render pass
 * (e.g. invisible Distant View or unrendered clouds) is immediately visible as an absent line.
 */
class DrawCallRecorder(
    private val maxRawEntries: Int = MAX_RAW_ENTRIES
) {
    private val entries = ArrayList<DeduplicatedDrawCallEntry>(64)
    private var rawCount = 0
    private var currentPass: String = "untagged"
    private var activeShader: Int = 0
    private val passDrawCounts = LinkedHashMap<String, Int>()
    private val seenSystems = LinkedHashSet<String>()

    val totalDrawCalls: Int get() = rawCount
    val deduplicatedEntries: List<DeduplicatedDrawCallEntry> get() = entries
    val recordedPasses: Map<String, Int> get() = passDrawCounts
    val activeSystems: Set<String> get() = seenSystems

    fun reset() {
        entries.clear()
        rawCount = 0
        currentPass = "untagged"
        activeShader = 0
        passDrawCounts.clear()
        seenSystems.clear()
    }

    fun beginPass(passName: String) {
        currentPass = passName
        seenSystems.add(passName)
    }

    fun endPass() {
        currentPass = "untagged"
    }

    fun markSystemActive(systemName: String) {
        seenSystems.add(systemName)
    }

    fun onShaderBound(programId: Int) {
        activeShader = programId
    }

    fun recordDraw(drawOp: String, mode: Int, count: Int, instanceCount: Int = 1) {
        if (rawCount >= maxRawEntries) return
        rawCount++
        passDrawCounts[currentPass] = (passDrawCounts[currentPass] ?: 0) + 1
        val call = RecordedDrawCall(
            passName = currentPass,
            drawOp = drawOp,
            mode = mode,
            count = count,
            instanceCount = instanceCount,
            shaderProgram = activeShader
        )
        val lastIdx = entries.lastIndex
        if (lastIdx >= 0 && entries[lastIdx].sample.signatureKey() == call.signatureKey()) {
            entries[lastIdx] = entries[lastIdx].copy(repeatCount = entries[lastIdx].repeatCount + 1)
        } else {
            entries.add(DeduplicatedDrawCallEntry(call, repeatCount = 1))
        }
    }

    fun formatDeduplicatedLog(): String = buildString {
        appendLine("=== Tessellate Rendering Smoke Draw-Call Log (total=$rawCount, collapsed=${entries.size}) ===")
        for (entry in entries) {
            appendLine(entry.formatLine())
        }
    }

    fun drawCountForPass(passName: String): Int = passDrawCounts[passName] ?: 0

    fun missingPasses(expectedPasses: Collection<String>): List<String> =
        expectedPasses.filter { drawCountForPass(it) <= 0 }

    companion object {
        const val MAX_RAW_ENTRIES: Int = 4096
    }
}

/**
 * Delegating [GraphicsBackend] wrapper that logs draw calls and shader binds into a [DrawCallRecorder].
 * Zero behavioral change to the underlying backend.
 */
class RecordingGraphicsBackend(
    private val delegate: GraphicsBackend,
    val recorder: DrawCallRecorder = DrawCallRecorder()
) : GraphicsBackend by delegate {

    override fun useProgram(program: Int) {
        recorder.onShaderBound(program)
        delegate.useProgram(program)
    }

    override fun drawArrays(mode: Int, first: Int, count: Int) {
        recorder.recordDraw("drawArrays", mode, count, 1)
        delegate.drawArrays(mode, first, count)
    }

    override fun drawElements(mode: Int, count: Int, type: Int, offset: Int) {
        recorder.recordDraw("drawElements", mode, count, 1)
        delegate.drawElements(mode, count, type, offset)
    }

    override fun drawElementsInstanced(mode: Int, count: Int, type: Int, offset: Int, instanceCount: Int) {
        recorder.recordDraw("drawElementsInstanced", mode, count, instanceCount)
        delegate.drawElementsInstanced(mode, count, type, offset, instanceCount)
    }
}
