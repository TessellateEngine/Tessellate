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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Bounded background chunk-meshing worker pool in `:core` (platform-independent):
 * - Uses `max(1, availableProcessors() - 1)` daemon worker threads so the GL/UI thread stays smooth.
 * - Dynamically resizes the underlying [ThreadPoolExecutor] whenever [workerThreadCount] changes.
 * - Workers generate raw [FloatArray] vertex buffers via [ChunkGeometryBuilder] off-thread without
 *   touching OpenGL or Android APIs.
 * - Outputs [ChunkMeshOutput] objects via [ConcurrentLinkedQueue] for the render thread in `:app`
 *   to upload to OpenGL.
 */
class ParallelChunkMesher(
    workerThreadCount: Int = defaultWorkerThreadCount(),
    @Volatile var inFlightBudget: Int = DEFAULT_IN_FLIGHT_BUDGET
) {
    private val resizeLock = Any()
    private val threadId = AtomicInteger(1)
    private val initialWorkers = workerThreadCount.coerceIn(1, MAX_WORKER_THREADS)
    private val executor = ThreadPoolExecutor(
        initialWorkers,
        initialWorkers,
        0L,
        TimeUnit.MILLISECONDS,
        LinkedBlockingQueue<Runnable>(MAX_EXECUTOR_QUEUE_CAPACITY)
    ) { runnable ->
        Thread(runnable, "Tessellate-Mesher-${threadId.getAndIncrement()}").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    @Volatile
    var workerThreadCount: Int = initialWorkers
        set(value) {
            val clamped = value.coerceIn(1, MAX_WORKER_THREADS)
            synchronized(resizeLock) {
                if (field == clamped && executor.corePoolSize == clamped && executor.maximumPoolSize == clamped) {
                    return
                }
                field = clamped
                // JDK ThreadPoolExecutor invariant: corePoolSize <= maximumPoolSize at every step.
                if (clamped > executor.maximumPoolSize) {
                    executor.maximumPoolSize = clamped
                    executor.corePoolSize = clamped
                } else {
                    executor.corePoolSize = clamped
                    executor.maximumPoolSize = clamped
                }
            }
        }

    val activeExecutorCorePoolSize: Int get() = executor.corePoolSize
    val activeExecutorMaxPoolSize: Int get() = executor.maximumPoolSize
    val activeExecutorPoolSize: Int get() = executor.poolSize

    val dispatcher: CoroutineDispatcher = executor.asCoroutineDispatcher()
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            LOGGER.log(Level.WARNING, "ParallelChunkMesher worker failed safely", throwable)
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + dispatcher + exceptionHandler)

    @Volatile
    private var isShutdown = false

    @Volatile var leavesQualityMode: LeavesQualityMode = LeavesQualityMode.DEFAULT
    @Volatile var smoothLightingConfig: SmoothLightingConfig = SmoothLightingConfig()
    @Volatile var ambientOcclusionEnabled: Boolean = true
    @Volatile var fpsEstimate: Int = 60

    val completedQueue = ConcurrentLinkedQueue<ChunkMeshOutput>()
    private val queuedPositionEpochs = ConcurrentHashMap<ChunkPos, Long>()
    private val inFlightCounter = AtomicInteger(0)
    private val queuedCounter = AtomicInteger(0)
    private val completedPendingCounter = AtomicInteger(0)
    private val jobsSubmittedCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val jobsStartedCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val jobsCompletedCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val jobsCancelledCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val clearEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private val threadLocalBuilder = ThreadLocal.withInitial { ChunkGeometryBuilder() }

    val queuedCount: Int
        get() = queuedCounter.get()

    val completedPendingCount: Int
        get() = completedPendingCounter.get()

    val inFlightCount: Int
        get() = inFlightCounter.get()

    val isBackpressured: Boolean
        get() = inFlightCounter.get() >= inFlightBudget || queuedCounter.get() >= MAX_QUEUED_CHUNKS

    val jobsSubmitted: Long get() = jobsSubmittedCounter.get()
    val jobsStarted: Long get() = jobsStartedCounter.get()
    val jobsCompleted: Long get() = jobsCompletedCounter.get()
    val jobsCancelled: Long get() = jobsCancelledCounter.get()

    fun diagnosticsSnapshot(): com.nitrous.tessellate.telemetry.MesherDiagnosticsSnapshot =
        com.nitrous.tessellate.telemetry.MesherDiagnosticsSnapshot(
            workerThreads = workerThreadCount,
            queuedCount = queuedCounter.get(),
            inFlightCount = inFlightCounter.get(),
            inFlightBudget = inFlightBudget,
            completedPendingCount = completedPendingCounter.get(),
            isBackpressured = isBackpressured,
            jobsSubmitted = jobsSubmittedCounter.get(),
            jobsStarted = jobsStartedCounter.get(),
            jobsCompleted = jobsCompletedCounter.get(),
            jobsCancelled = jobsCancelledCounter.get()
        )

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
        if (queuedCounter.get() >= MAX_QUEUED_CHUNKS) {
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
        queuedCounter.incrementAndGet()
        jobsSubmittedCounter.incrementAndGet()
        try {
            scope.launch {
                var offered = false
                jobsStartedCounter.incrementAndGet()
                try {
                    if (!isShutdown && !world.isDestroyed &&
                        clearEpoch.get() == submitEpoch &&
                        (forceRebuild || chunk.needsMeshRebuild)
                    ) {
                        val builder = threadLocalBuilder.get() ?: ChunkGeometryBuilder()
                        val output = builder.buildChunkGeometry(
                            world = world,
                            chunk = chunk,
                            tileResolver = tileResolver,
                            leavesQualityMode = leavesQualityMode,
                            smoothLightingConfig = smoothLightingConfig,
                            ambientOcclusionEnabled = ambientOcclusionEnabled,
                            fpsEstimate = fpsEstimate
                        )
                        if (!isShutdown && !world.isDestroyed && clearEpoch.get() == submitEpoch) {
                            completedQueue.offer(output)
                            completedPendingCounter.incrementAndGet()
                            jobsCompletedCounter.incrementAndGet()
                            offered = true
                        } else {
                            jobsCancelledCounter.incrementAndGet()
                        }
                    } else {
                        jobsCancelledCounter.incrementAndGet()
                    }
                } catch (e: CancellationException) {
                    jobsCancelledCounter.incrementAndGet()
                    throw e
                } catch (t: Throwable) {
                    jobsCancelledCounter.incrementAndGet()
                    LOGGER.log(Level.WARNING, "Failed meshing chunk $pos off-thread", t)
                } finally {
                    if (queuedPositionEpochs.remove(pos, submitEpoch)) {
                        queuedCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
                    }
                    if (!offered && clearEpoch.get() == submitEpoch) {
                        inFlightCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
                    }
                }
            }
            return true
        } catch (_: RejectedExecutionException) {
            if (queuedPositionEpochs.remove(pos, submitEpoch)) {
                queuedCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
            }
            jobsCancelledCounter.incrementAndGet()
            if (clearEpoch.get() == submitEpoch) {
                inFlightCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
            }
            return false
        } catch (t: Throwable) {
            if (queuedPositionEpochs.remove(pos, submitEpoch)) {
                queuedCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
            }
            jobsCancelledCounter.incrementAndGet()
            if (clearEpoch.get() == submitEpoch) {
                inFlightCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
            }
            LOGGER.log(Level.WARNING, "Failed scheduling chunk mesh for $pos", t)
            return false
        }
    }

    fun pollCompletedMesh(): ChunkMeshOutput? {
        val output = completedQueue.poll() ?: return null
        completedPendingCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
        inFlightCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
        return output
    }

    fun isQueued(pos: ChunkPos): Boolean = queuedPositionEpochs.containsKey(pos)

    fun clearPending() {
        clearEpoch.incrementAndGet()
        val cancelled = queuedCounter.getAndSet(0) + completedPendingCounter.getAndSet(0)
        if (cancelled > 0) jobsCancelledCounter.addAndGet(cancelled.toLong())
        completedQueue.clear()
        queuedPositionEpochs.clear()
        inFlightCounter.set(0)
    }

    fun shutdown() {
        isShutdown = true
        clearEpoch.incrementAndGet()
        val cancelled = queuedCounter.getAndSet(0) + completedPendingCounter.getAndSet(0)
        if (cancelled > 0) jobsCancelledCounter.addAndGet(cancelled.toLong())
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
        const val MAX_WORKER_THREADS: Int = 16
        const val MAX_EXECUTOR_QUEUE_CAPACITY: Int = 128

        fun defaultWorkerThreadCount(): Int {
            return (Runtime.getRuntime().availableProcessors() - 1).coerceAtLeast(1)
        }
    }
}
