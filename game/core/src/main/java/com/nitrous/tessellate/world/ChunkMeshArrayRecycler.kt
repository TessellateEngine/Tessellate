package com.nitrous.tessellate.world

import java.util.concurrent.atomic.AtomicLong

/**
 * Bounded, thread-safe recycler for CPU chunk-mesh backing arrays ([FloatArray] / [ShortArray]).
 *
 * Ownership contract (NHPHP):
 * - [ChunkGeometryBuilder] borrows initial/grown arrays exclusively for the chunk currently being
 *   built, then transfers ownership to [ChunkMeshOutput].
 * - [ChunkMesh.trimCpuArrays] returns detached arrays ONLY after synchronous GPU upload succeeds
 *   (`allReady == true`) or on [ChunkMesh.release], clearing the mesh field to `EMPTY_*_ARRAY`
 *   immediately so an array can never be double-returned or mutated while in flight.
 * - Pools are strictly bounded per power-of-two bucket and reject oversized outlier arrays.
 */
class ChunkMeshArrayRecycler(
    val maxArraysPerBucket: Int = DEFAULT_MAX_ARRAYS_PER_BUCKET,
    val maxFloatArrayLength: Int = DEFAULT_MAX_FLOAT_ARRAY_LENGTH,
    val maxShortArrayLength: Int = DEFAULT_MAX_SHORT_ARRAY_LENGTH
) {
    private val lock = Any()
    private val floatBuckets = Array(BUCKET_COUNT) { ArrayDeque<FloatArray>(maxArraysPerBucket) }
    private val shortBuckets = Array(BUCKET_COUNT) { ArrayDeque<ShortArray>(maxArraysPerBucket) }

    private val floatRentedCounter = AtomicLong(0L)
    private val floatAllocatedCounter = AtomicLong(0L)
    private val floatReturnedCounter = AtomicLong(0L)
    private val floatDroppedCounter = AtomicLong(0L)

    private val shortRentedCounter = AtomicLong(0L)
    private val shortAllocatedCounter = AtomicLong(0L)
    private val shortReturnedCounter = AtomicLong(0L)
    private val shortDroppedCounter = AtomicLong(0L)

    val floatRentedFromPool: Long get() = floatRentedCounter.get()
    val floatAllocatedFresh: Long get() = floatAllocatedCounter.get()
    val floatReturned: Long get() = floatReturnedCounter.get()
    val floatDroppedOverflow: Long get() = floatDroppedCounter.get()

    val shortRentedFromPool: Long get() = shortRentedCounter.get()
    val shortAllocatedFresh: Long get() = shortAllocatedCounter.get()
    val shortReturned: Long get() = shortReturnedCounter.get()
    val shortDroppedOverflow: Long get() = shortDroppedCounter.get()

    val totalRentedFromPool: Long get() = floatRentedCounter.get() + shortRentedCounter.get()
    val totalAllocatedFresh: Long get() = floatAllocatedCounter.get() + shortAllocatedCounter.get()
    val totalReturned: Long get() = floatReturnedCounter.get() + shortReturnedCounter.get()

    val pooledFloatArrayCount: Int
        get() = synchronized(lock) {
            var count = 0
            for (i in 0 until floatBuckets.size) count += floatBuckets[i].size
            count
        }

    val pooledShortArrayCount: Int
        get() = synchronized(lock) {
            var count = 0
            for (i in 0 until shortBuckets.size) count += shortBuckets[i].size
            count
        }

    fun borrowFloatArray(minLength: Int): FloatArray {
        val targetLen = ceilPow2(minLength.coerceAtLeast(MIN_BUCKET_LEN))
        val bucket = bucketIndex(targetLen)
        if (bucket in 0 until BUCKET_COUNT && targetLen <= maxFloatArrayLength) {
            synchronized(lock) {
                val deque = floatBuckets[bucket]
                if (deque.isNotEmpty()) {
                    floatRentedCounter.incrementAndGet()
                    return deque.removeLast()
                }
            }
        }
        floatAllocatedCounter.incrementAndGet()
        return FloatArray(if (targetLen <= maxFloatArrayLength) targetLen else minLength)
    }

    fun returnFloatArray(array: FloatArray) {
        val len = array.size
        if (len < MIN_BUCKET_LEN || len > maxFloatArrayLength || (len and (len - 1)) != 0) {
            if (len > maxFloatArrayLength) floatDroppedCounter.incrementAndGet()
            return
        }
        val bucket = bucketIndex(len)
        if (bucket !in 0 until BUCKET_COUNT) {
            floatDroppedCounter.incrementAndGet()
            return
        }
        synchronized(lock) {
            val deque = floatBuckets[bucket]
            if (deque.size < maxArraysPerBucket) {
                deque.addLast(array)
                floatReturnedCounter.incrementAndGet()
            } else {
                floatDroppedCounter.incrementAndGet()
            }
        }
    }

    fun borrowShortArray(minLength: Int): ShortArray {
        val targetLen = ceilPow2(minLength.coerceAtLeast(MIN_BUCKET_LEN))
        val bucket = bucketIndex(targetLen)
        if (bucket in 0 until BUCKET_COUNT && targetLen <= maxShortArrayLength) {
            synchronized(lock) {
                val deque = shortBuckets[bucket]
                if (deque.isNotEmpty()) {
                    shortRentedCounter.incrementAndGet()
                    return deque.removeLast()
                }
            }
        }
        shortAllocatedCounter.incrementAndGet()
        return ShortArray(if (targetLen <= maxShortArrayLength) targetLen else minLength)
    }

    fun returnShortArray(array: ShortArray) {
        val len = array.size
        if (len < MIN_BUCKET_LEN || len > maxShortArrayLength || (len and (len - 1)) != 0) {
            if (len > maxShortArrayLength) shortDroppedCounter.incrementAndGet()
            return
        }
        val bucket = bucketIndex(len)
        if (bucket !in 0 until BUCKET_COUNT) {
            shortDroppedCounter.incrementAndGet()
            return
        }
        synchronized(lock) {
            val deque = shortBuckets[bucket]
            if (deque.size < maxArraysPerBucket) {
                deque.addLast(array)
                shortReturnedCounter.incrementAndGet()
            } else {
                shortDroppedCounter.incrementAndGet()
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            for (i in 0 until floatBuckets.size) floatBuckets[i].clear()
            for (i in 0 until shortBuckets.size) shortBuckets[i].clear()
        }
    }

    fun resetStats() {
        floatRentedCounter.set(0L)
        floatAllocatedCounter.set(0L)
        floatReturnedCounter.set(0L)
        floatDroppedCounter.set(0L)
        shortRentedCounter.set(0L)
        shortAllocatedCounter.set(0L)
        shortReturnedCounter.set(0L)
        shortDroppedCounter.set(0L)
    }

    private fun bucketIndex(pow2Len: Int): Int {
        // 512 -> 0, 1024 -> 1, ..., 65536 -> 7
        return Integer.numberOfTrailingZeros(pow2Len) - MIN_BUCKET_SHIFT
    }

    private fun ceilPow2(value: Int): Int {
        if (value <= MIN_BUCKET_LEN) return MIN_BUCKET_LEN
        val highest = Integer.highestOneBit(value - 1)
        val next = highest shl 1
        return if (next <= 0) value else next
    }

    companion object {
        private const val MIN_BUCKET_SHIFT = 9 // 512
        private const val MIN_BUCKET_LEN = 1 shl MIN_BUCKET_SHIFT // 512
        private const val BUCKET_COUNT = 8 // 512 .. 65536
        const val DEFAULT_MAX_ARRAYS_PER_BUCKET = 16
        const val DEFAULT_MAX_FLOAT_ARRAY_LENGTH = 65_536
        const val DEFAULT_MAX_SHORT_ARRAY_LENGTH = 65_536

        val shared: ChunkMeshArrayRecycler = ChunkMeshArrayRecycler()
    }
}
