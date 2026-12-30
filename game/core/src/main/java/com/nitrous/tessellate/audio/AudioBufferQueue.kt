package com.nitrous.tessellate.audio

import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounded wait-free single-producer single-consumer (SPSC) ring buffer transferring integer
 * [AudioBufferPool] indices between [AudioMixer] and the real-time audio callback.
 *
 * Transfers primitive `Int` indices via a preallocated [IntArray] to avoid object allocation,
 * boxing, or blocking synchronization on the real-time audio thread.
 */
class AudioBufferQueue(val capacity: Int) {
    init {
        require(capacity >= 1) { "AudioBufferQueue capacity must be >= 1" }
    }

    private val ringSize = capacity + 1
    private val ring = IntArray(ringSize)
    private val writePos = AtomicInteger(0)
    private val readPos = AtomicInteger(0)

    /** Producer-only: pushes a buffer slot index, or returns false if full. */
    fun offer(bufferIndex: Int): Boolean {
        val w = writePos.get()
        val nextW = if (w + 1 == ringSize) 0 else w + 1
        if (nextW == readPos.get()) {
            return false
        }
        ring[w] = bufferIndex
        writePos.lazySet(nextW)
        return true
    }

    /** Consumer-only: pops next buffer slot index, or returns [EMPTY] (-1) without boxing. */
    fun poll(): Int {
        val r = readPos.get()
        val w = writePos.get()
        if (r == w) {
            return EMPTY
        }
        val value = ring[r]
        val nextR = if (r + 1 == ringSize) 0 else r + 1
        readPos.lazySet(nextR)
        return value
    }

    fun size(): Int {
        val w = writePos.get()
        val r = readPos.get()
        return if (w >= r) w - r else (ringSize - r + w)
    }

    fun isEmpty(): Boolean = readPos.get() == writePos.get()

    fun isFull(): Boolean {
        val w = writePos.get()
        val nextW = if (w + 1 == ringSize) 0 else w + 1
        return nextW == readPos.get()
    }

    fun clear() {
        readPos.set(0)
        writePos.set(0)
    }

    companion object {
        const val EMPTY = -1
    }
}
