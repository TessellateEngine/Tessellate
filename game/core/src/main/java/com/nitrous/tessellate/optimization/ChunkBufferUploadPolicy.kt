package com.nitrous.tessellate.optimization

import kotlin.math.ceil

enum class BufferUploadMethod {
    BUFFER_DATA_ALLOC,
    BUFFER_SUB_DATA
}

data class BufferUploadDecision(
    val method: BufferUploadMethod,
    val newCapacityBytes: Int,
    val uploadBytes: Int
)

/**
 * TDD-034b Section 2.1 — Chunk `glBufferSubData` upload tracker with dynamic capacity growth.
 *
 * When [subDataEnabled] is `false` (default until benchmark confirms), always selects
 * [BufferUploadMethod.BUFFER_DATA_ALLOC] matching legacy `ChunkMesh` behavior.
 */
class ChunkBufferUploadTracker(
    var subDataEnabled: Boolean = false,
    val growthFactor: Float = DEFAULT_GROWTH_FACTOR,
    val minCapacityBytes: Int = DEFAULT_MIN_CAPACITY_BYTES
) {
    var allocatedCapacityBytes: Int = 0
        private set
    var lastUploadedBytes: Int = 0
        private set
    var subDataUploadCount: Long = 0L
        private set
    var bufferDataAllocCount: Long = 0L
        private set

    fun decideUpload(requiredBytes: Int): BufferUploadDecision {
        val safeRequired = requiredBytes.coerceAtLeast(0)
        if (!subDataEnabled || safeRequired == 0) {
            allocatedCapacityBytes = safeRequired
            lastUploadedBytes = safeRequired
            bufferDataAllocCount++
            return BufferUploadDecision(
                method = BufferUploadMethod.BUFFER_DATA_ALLOC,
                newCapacityBytes = safeRequired,
                uploadBytes = safeRequired
            )
        }

        if (allocatedCapacityBytes > 0 && safeRequired <= allocatedCapacityBytes) {
            lastUploadedBytes = safeRequired
            subDataUploadCount++
            return BufferUploadDecision(
                method = BufferUploadMethod.BUFFER_SUB_DATA,
                newCapacityBytes = allocatedCapacityBytes,
                uploadBytes = safeRequired
            )
        }

        val grownBase = if (allocatedCapacityBytes > 0) allocatedCapacityBytes else minCapacityBytes
        val grownCap = maxOf(
            safeRequired,
            ceil(grownBase.toDouble() * growthFactor.toDouble()).toInt()
        )
        allocatedCapacityBytes = grownCap
        lastUploadedBytes = safeRequired
        bufferDataAllocCount++
        return BufferUploadDecision(
            method = BufferUploadMethod.BUFFER_DATA_ALLOC,
            newCapacityBytes = grownCap,
            uploadBytes = safeRequired
        )
    }

    fun reset() {
        allocatedCapacityBytes = 0
        lastUploadedBytes = 0
    }

    companion object {
        const val DEFAULT_GROWTH_FACTOR = 1.5f
        const val DEFAULT_MIN_CAPACITY_BYTES = 1_024
    }
}
