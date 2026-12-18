package com.nitrous.tessellate.audio

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated single-thread coroutine-backed executor named `Tessellate-Audio`.
 * Responsible for voice coordination, lifecycle management, scheduling, and asset decode
 * coordination. Never shares a thread with the real-time Oboe audio callback.
 */
class AudioDispatcher {
    private val threadRef = AtomicReference<Thread?>(null)
    private val shutdownRequested = AtomicBoolean(false)

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, THREAD_NAME).apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
            threadRef.set(this)
        }
    }

    private val coroutineDispatcherImpl: ExecutorCoroutineDispatcher = executor.asCoroutineDispatcher()
    val dispatcher: CoroutineDispatcher
        get() = coroutineDispatcherImpl

    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + coroutineDispatcherImpl)

    fun isOnDispatcherThread(): Boolean = Thread.currentThread() === threadRef.get()

    fun getThreadName(): String = threadRef.get()?.name ?: THREAD_NAME

    fun isShutdown(): Boolean = shutdownRequested.get() || executor.isShutdown

    fun submit(task: () -> Unit) {
        if (shutdownRequested.get() || executor.isShutdown) return
        if (isOnDispatcherThread()) {
            task()
            return
        }
        executor.execute(task)
    }

    fun <T> submitBlocking(task: () -> T): T {
        if (isOnDispatcherThread()) {
            return task()
        }
        if (shutdownRequested.get() || executor.isShutdown) {
            return task()
        }
        return try {
            executor.submit(Callable { task() }).get()
        } catch (e: ExecutionException) {
            throw (e.cause ?: e)
        }
    }

    fun launch(block: suspend CoroutineScope.() -> Unit): Job {
        return scope.launch(block = block)
    }

    fun shutdown() {
        if (!shutdownRequested.compareAndSet(false, true)) return
        scope.cancel()
        coroutineDispatcherImpl.close()
        executor.shutdown()
    }

    companion object {
        const val THREAD_NAME = "Tessellate-Audio"
    }
}
