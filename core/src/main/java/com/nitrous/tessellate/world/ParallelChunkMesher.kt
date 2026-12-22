package com.nitrous.tessellate.world

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Bounded background chunk-meshing worker pool in `:core` (platform-independent):
 * - Uses `max(1, availableProcessors() - 1)` daemon worker threads so the GL/UI thread stays smooth.
 * - Workers generate raw [FloatArray] vertex buffers via [ChunkGeometryBuilder] off-thread without
 *   touching OpenGL or Android APIs.
 * - Outputs [ChunkMeshOutput] objects via [ConcurrentLinkedQueue] for the render thread in `:app`
 *   to upload to OpenGL.
 */
class ParallelChunkMesher(
    val workerThreadCount: Int = defaultWorkerThreadCount(),
    val inFlightBudget: Int = DEFAULT_IN_FLIGHT_BUDGET
) {
    private val threadId = AtomicInteger(1)
    private val executor = Executors.newFixedThreadPool(workerThreadCount.coerceAtLeast(1)) { runnable ->
        Thread(runnable, "Tessellate-Mesher-${threadId.getAndIncrement()}").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }
    val dispatcher: CoroutineDispatcher = executor.asCoroutineDispatcher()
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            LOGGER.log(Level.WARNING, "ParallelChunkMesher worker failed safely", throwable)
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + dispatcher + exceptionHandler)

    @Volatile
    private var isShutdown = false

    val completedQueue = ConcurrentLinkedQueue<ChunkMeshOutput>()
    private val queuedPositionEpochs = ConcurrentHashMap<ChunkPos, Long>()
    private val inFlightCounter = AtomicInteger(0)
    private val clearEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private val threadLocalBuilder = ThreadLocal.withInitial { ChunkGeometryBuilder() }

    val queuedCount: Int
        get() = queuedPositionEpochs.size

    val completedPendingCount: Int
        get() = completedQueue.size

    val inFlightCount: Int
        get() = inFlightCounter.get()

    val isBackpressured: Boolean
        get() = inFlightCounter.get() >= inFlightBudget || queuedPositionEpochs.size >= MAX_QUEUED_CHUNKS

    fun canAcceptJob(): Boolean {
        return !isShutdown &&
            queuedPositionEpochs.size < MAX_QUEUED_CHUNKS &&
            inFlightCounter.get() < inFlightBudget
    }

    /**
     * Submits [chunk] for asynchronous off-thread [FloatArray] mesh generation if not already queued
     * and within both [MAX_QUEUED_CHUNKS] and [inFlightBudget] backpressure limits.
     */
    fun submitDirtyChunk(
        chunk: Chunk,
        world: World,
        tileResolver: AtlasTileResolver,
        forceRebuild: Boolean = false
    ): Boolean {
        if (isShutdown || world.isDestroyed) {
            return false
        }
        if (queuedPositionEpochs.size >= MAX_QUEUED_CHUNKS) {
            return false
        }
        val reserved = inFlightCounter.incrementAndGet()
        if (reserved > inFlightBudget) {
            inFlightCounter.decrementAndGet()
            return false
        }
        val pos = chunk.pos
        val submitEpoch = clearEpoch.get()
        if (queuedPositionEpochs.putIfAbsent(pos, submitEpoch) != null) {
            inFlightCounter.decrementAndGet()
            return false
        }
        try {
            scope.launch {
                var offered = false
                try {
                    if (!isShutdown && !world.isDestroyed &&
                        clearEpoch.get() == submitEpoch &&
                        (forceRebuild || chunk.needsMeshRebuild)
                    ) {
                        val builder = threadLocalBuilder.get() ?: ChunkGeometryBuilder()
                        val output = builder.buildChunkGeometry(world, chunk, tileResolver)
                        if (!isShutdown && !world.isDestroyed && clearEpoch.get() == submitEpoch) {
                            completedQueue.offer(output)
                            offered = true
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    LOGGER.log(Level.WARNING, "Failed meshing chunk $pos off-thread", t)
                } finally {
                    queuedPositionEpochs.remove(pos, submitEpoch)
                    if (!offered && clearEpoch.get() == submitEpoch) {
                        inFlightCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
                    }
                }
            }
            return true
        } catch (_: RejectedExecutionException) {
            queuedPositionEpochs.remove(pos, submitEpoch)
            if (clearEpoch.get() == submitEpoch) {
                inFlightCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
            }
            return false
        } catch (t: Throwable) {
            queuedPositionEpochs.remove(pos, submitEpoch)
            if (clearEpoch.get() == submitEpoch) {
                inFlightCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
            }
            LOGGER.log(Level.WARNING, "Failed scheduling chunk mesh for $pos", t)
            return false
        }
    }

    fun pollCompletedMesh(): ChunkMeshOutput? {
        val output = completedQueue.poll() ?: return null
        inFlightCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
        return output
    }

    fun isQueued(pos: ChunkPos): Boolean = queuedPositionEpochs.containsKey(pos)

    fun clearPending() {
        clearEpoch.incrementAndGet()
        completedQueue.clear()
        queuedPositionEpochs.clear()
        inFlightCounter.set(0)
    }

    fun shutdown() {
        isShutdown = true
        clearEpoch.incrementAndGet()
        scope.cancel()
        executor.shutdownNow()
        completedQueue.clear()
        queuedPositionEpochs.clear()
        inFlightCounter.set(0)
    }

    companion object {
        private val LOGGER: Logger = Logger.getLogger(ParallelChunkMesher::class.java.name)
        const val MAX_QUEUED_CHUNKS: Int = 24
        const val DEFAULT_IN_FLIGHT_BUDGET: Int = 50

        fun defaultWorkerThreadCount(): Int {
            return (Runtime.getRuntime().availableProcessors() - 1).coerceAtLeast(1)
        }
    }
}
