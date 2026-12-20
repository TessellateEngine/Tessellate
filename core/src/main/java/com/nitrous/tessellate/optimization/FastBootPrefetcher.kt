package com.nitrous.tessellate.optimization

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Scheduling policy states for TDD-034b Section 1.3 FastBoot class prefetching.
 */
enum class PrefetchPressureState {
    NORMAL,
    HEAVY_CPU,
    MEMORY_PRESSURE,
    THERMAL_PRESSURE,
    SHUTDOWN
}

/**
 * Platform adapter interface separating Android ART and desktop JVM class prefetch behavior.
 * Implementations MUST load classes without running static initializers (`initialize = false`).
 */
fun interface FastBootAdapter {
    fun loadClassWithoutInit(className: String, classLoader: ClassLoader): Boolean
}

class DefaultJvmFastBootAdapter : FastBootAdapter {
    override fun loadClassWithoutInit(className: String, classLoader: ClassLoader): Boolean {
        return try {
            Class.forName(className, false, classLoader)
            true
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Persisted startup class catalog saved to disk and reused across subsequent startups.
 * Resettable from Debug Settings so it re-benchmarks on the next launch.
 */
class FastBootCatalogStore(
    val catalogFile: File? = null
) {
    @Volatile
    var needsRebenchmarkNextLaunch: Boolean = false
        private set

    fun saveCatalog(classNames: List<String>): Boolean {
        val file = catalogFile ?: return false
        return try {
            file.parentFile?.mkdirs()
            val cleaned = classNames.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            file.writeText(cleaned.joinToString("\n"), Charsets.UTF_8)
            needsRebenchmarkNextLaunch = false
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun loadCatalog(): List<String> {
        val file = catalogFile ?: return emptyList()
        if (!file.isFile) {
            needsRebenchmarkNextLaunch = true
            return emptyList()
        }
        return try {
            val lines = file.readLines(Charsets.UTF_8)
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .distinct()
            if (lines.isEmpty()) {
                needsRebenchmarkNextLaunch = true
            }
            lines
        } catch (_: Throwable) {
            needsRebenchmarkNextLaunch = true
            emptyList()
        }
    }

    /**
     * Resets persisted catalog so the next launch re-benchmarks and rebuilds it.
     */
    fun reset(): Boolean {
        needsRebenchmarkNextLaunch = true
        val file = catalogFile ?: return true
        return try {
            if (file.exists()) file.delete() else true
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Background class prefetcher (TDD-034b Section 1.3).
 *
 * - Single worker initially at `Thread.NORM_PRIORITY`.
 * - Critical startup initialization NEVER waits for prefetch.
 * - Gated OFF by default until benchmark confirmation passes.
 * - Refuses to prefetch classes that belong to GL/audio/Activity initialization surfaces.
 */
class FastBootPrefetcher(
    private val adapter: FastBootAdapter = DefaultJvmFastBootAdapter(),
    val catalogStore: FastBootCatalogStore = FastBootCatalogStore(),
    var enabled: Boolean = false
) {
    private val cancelled = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val loaded = AtomicInteger(0)
    private val skipped = AtomicInteger(0)

    @Volatile
    var pressureState: PrefetchPressureState = PrefetchPressureState.NORMAL

    @Volatile
    private var workerThread: Thread? = null

    val loadedCount: Int get() = loaded.get()
    val skippedCount: Int get() = skipped.get()
    val isCancelled: Boolean get() = cancelled.get()
    val isRunning: Boolean get() = running.get()

    /**
     * Executes prefetch synchronously for deterministic unit testing or worker thread execution.
     * Respects [pressureState] and never runs static initializers.
     */
    fun runPrefetch(
        classNames: List<String>,
        classLoader: ClassLoader = FastBootPrefetcher::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
        throttleDelayMs: Long = 0L
    ): Int {
        if (!enabled) return 0
        if (pressureState == PrefetchPressureState.SHUTDOWN ||
            pressureState == PrefetchPressureState.MEMORY_PRESSURE
        ) {
            return 0
        }

        var count = 0
        for (raw in classNames) {
            val state = pressureState
            if (cancelled.get() || state == PrefetchPressureState.SHUTDOWN) {
                break
            }
            if (state == PrefetchPressureState.MEMORY_PRESSURE) {
                break
            }
            val className = raw.trim()
            if (className.isEmpty() || !isSafeToPrefetch(className)) {
                skipped.incrementAndGet()
                continue
            }
            if (state == PrefetchPressureState.HEAVY_CPU || state == PrefetchPressureState.THERMAL_PRESSURE) {
                // Reduce activity under CPU or thermal pressure
                if (throttleDelayMs > 0L) {
                    try {
                        Thread.sleep(throttleDelayMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
            if (adapter.loadClassWithoutInit(className, classLoader)) {
                loaded.incrementAndGet()
                count++
            }
        }
        return count
    }

    /**
     * Launches a single daemon worker thread at normal priority without blocking the caller.
     */
    fun startPrefetchAsync(
        classNames: List<String>,
        classLoader: ClassLoader = FastBootPrefetcher::class.java.classLoader ?: ClassLoader.getSystemClassLoader()
    ) {
        if (!enabled || classNames.isEmpty()) return
        if (cancelled.get() || pressureState == PrefetchPressureState.SHUTDOWN) return
        if (!running.compareAndSet(false, true)) return

        val thread = Thread({
            try {
                runPrefetch(classNames, classLoader, throttleDelayMs = THROTTLED_DELAY_MS)
            } finally {
                running.set(false)
            }
        }, "Tessellate-FastBoot").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY
        }
        workerThread = thread
        thread.start()
    }

    fun cancelForShutdown() {
        cancelled.set(true)
        pressureState = PrefetchPressureState.SHUTDOWN
        workerThread?.interrupt()
        workerThread = null
    }

    fun resetState() {
        cancelled.set(false)
        pressureState = PrefetchPressureState.NORMAL
        loaded.set(0)
        skipped.set(0)
    }

    companion object {
        private const val THROTTLED_DELAY_MS = 10L

        private val UNSAFE_SUBSTRINGS = arrayOf(
            "Activity",
            "Gles",
            "GLSurfaceView",
            "Oboe",
            "AudioTrack",
            "OpenGL"
        )

        /**
         * Conservative filter avoiding classes that might touch Activity/GL/audio subsystems.
         */
        fun isSafeToPrefetch(className: String): Boolean {
            for (token in UNSAFE_SUBSTRINGS) {
                if (className.contains(token)) return false
            }
            return true
        }
    }
}
