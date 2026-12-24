package com.nitrous.tessellate.api

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

class Tdd035aApiResultContractTest {

    @Test
    fun `global uniqueness sweep confirms zero code collisions across all domains`() {
        val seen = HashMap<Int, Pair<ApiCodeDomain, ApiCodedResult>>()
        var totalEntries = 0

        for (domain in ApiCodeCatalog.ALL_DOMAINS) {
            assertTrue("Domain ${domain.domainName} must not be empty", domain.entries.isNotEmpty())
            for (entry in domain.entries) {
                val previous = seen.put(entry.code, domain to entry)
                assertNull(
                    "Code collision on ${entry.code}: ${previous?.first?.domainName}.${previous?.second} vs ${domain.domainName}.$entry",
                    previous
                )
                totalEntries++
            }
        }

        assertEquals(54, totalEntries)
        assertEquals(totalEntries, ApiCodeCatalog.ALL_CODES.size)
        assertEquals(totalEntries, seen.size)
    }

    @Test
    fun `reserved domain ranges do not overlap and contain all enum values`() {
        val domains = ApiCodeCatalog.ALL_DOMAINS
        assertEquals(10, domains.size) // common + 9 domain enums

        for (i in domains.indices) {
            val a = domains[i]
            for (entry in a.entries) {
                assertTrue(
                    "Entry $entry (${entry.code}) falls outside ${a.domainName} range ${a.reservedRange}",
                    entry.code in a.reservedRange
                )
                assertEquals(a, ApiCodeCatalog.domainFor(entry.code))
                assertSame(entry, ApiCodeCatalog.entryFor(entry.code))
            }
            for (j in i + 1 until domains.size) {
                val b = domains[j]
                val overlaps = a.reservedRange.first <= b.reservedRange.last &&
                    b.reservedRange.first <= a.reservedRange.last
                assertFalse(
                    "Reserved ranges overlap between ${a.domainName} (${a.reservedRange}) and ${b.domainName} (${b.reservedRange})",
                    overlaps
                )
            }
        }
    }

    @Test
    fun `numeric assignments match locked TDD-035a tables`() {
        assertEquals(0, ApiResultCode.OK.code)
        assertEquals(1, ApiResultCode.NO_PERMISSION.code)
        assertEquals(2, ApiResultCode.INVALID_ARGUMENT.code)
        assertEquals(3, ApiResultCode.INTERNAL_ERROR.code)

        assertEquals(100, SettingsCode.INVALID_TAB.code)
        assertEquals(101, SettingsCode.INVALID_SECTION.code)
        assertEquals(102, SettingsCode.INVALID_SETTING.code)
        assertEquals(103, SettingsCode.DUPLICATE_ID.code)
        assertEquals(104, SettingsCode.OWNER_MISMATCH.code)
        assertEquals(105, SettingsCode.ISLAND_NOT_FOUND.code)
        assertEquals(106, SettingsCode.SETTING_NOT_FOUND.code)
        assertEquals(107, SettingsCode.SECTION_NOT_FOUND.code)

        assertEquals(200, WorldgenPassCode.INVALID_STAGE.code)
        assertEquals(201, WorldgenPassCode.INVALID_VERB.code)
        assertEquals(202, WorldgenPassCode.INVALID_PASS_ID.code)
        assertEquals(203, WorldgenPassCode.DUPLICATE_PASS_ID.code)
        assertEquals(204, WorldgenPassCode.PASS_NOT_FOUND.code)
        assertEquals(205, WorldgenPassCode.OWNER_MISMATCH.code)
        assertEquals(206, WorldgenPassCode.ORDERING_CONFLICT.code)
        assertEquals(207, WorldgenPassCode.ORDERING_CYCLE.code)

        assertEquals(300, WorldgenWriterCode.INVALID_BLOCK.code)
        assertEquals(301, WorldgenWriterCode.OUT_OF_BOUNDS.code)
        assertEquals(302, WorldgenWriterCode.BUDGET_EXCEEDED.code)
        assertEquals(303, WorldgenWriterCode.PROTECTED_BLOCK.code)
        assertEquals(304, WorldgenWriterCode.EXCLUDED_BLOCK.code)
        assertEquals(305, WorldgenWriterCode.READ_ONLY.code)

        assertEquals(400, WorldFillCode.OUT_OF_BOUNDS.code)
        assertEquals(401, WorldFillCode.TOO_LARGE.code)
        assertEquals(402, WorldFillCode.INVALID_BLOCK.code)
        assertEquals(403, WorldFillCode.INVALID_SHAPE.code)
        assertEquals(404, WorldFillCode.INVALID_REPLACE.code)
        assertEquals(405, WorldFillCode.PROTECTED_REGION.code)
        assertEquals(406, WorldFillCode.BUDGET_EXCEEDED.code)

        assertEquals(500, BenchmarkCode.ALREADY_RUNNING.code)
        assertEquals(501, BenchmarkCode.CONSENT_REQUIRED.code)
        assertEquals(502, BenchmarkCode.UNAVAILABLE.code)
        assertEquals(503, BenchmarkCode.FAILED.code)
        assertEquals(504, BenchmarkCode.CANCELLED.code)
        assertEquals(505, BenchmarkCode.NO_PATHS.code)

        assertEquals(600, SimdCode.NOT_COMPILED_IN.code)
        assertEquals(601, SimdCode.NOT_SUPPORTED.code)
        assertEquals(602, SimdCode.BENCHMARK_REQUIRED.code)
        assertEquals(603, SimdCode.UNKNOWN_PATH.code)

        assertEquals(700, AddonCode.TARGET_NOT_LOADED.code)
        assertEquals(701, AddonCode.TARGET_MISMATCH.code)
        assertEquals(702, AddonCode.TARGET_GRANT_INACTIVE.code)
        assertEquals(703, AddonCode.OWNER_MISMATCH.code)
        assertEquals(704, AddonCode.RESOURCE_NOT_FOUND.code)
        assertEquals(705, AddonCode.HOOK_NOT_DECLARED.code)
        assertEquals(706, AddonCode.TARGET_INCOMPATIBLE.code)

        assertEquals(800, ModQueryCode.INVALID_MOD_ID.code)

        assertEquals(900, EngineControlCode.INVALID_MODE.code)
        assertEquals(901, EngineControlCode.INVALID_THRESHOLD.code)
        assertEquals(902, EngineControlCode.INVALID_TICK_RATE.code)
    }

    @Test
    fun `detail is diagnostic only and never required for branching`() {
        val okNull = ApiResult(ApiResultCode.OK.code, detail = null)
        val okMsg = ApiResult(ApiResultCode.OK.code, detail = "everything went great")
        assertTrue(okNull.isOk)
        assertTrue(okMsg.isOk)
        assertEquals(okNull.code, okMsg.code)
        assertSame(ApiResult.OK, ApiResult.ok(null))
        assertSame(ApiResult.OK, ApiResult.of(ApiResultCode.OK, null))

        val noDetail = ApiResult(WorldFillCode.PROTECTED_REGION.code, detail = null)
        val withDetail = ApiResult(WorldFillCode.PROTECTED_REGION.code, detail = "structure at (12, 64, -8)")

        fun branch(result: ApiResult): String = when (result.code) {
            ApiResultCode.OK.code -> "ok"
            WorldFillCode.PROTECTED_REGION.code -> "protected"
            else -> "other"
        }

        assertFalse(noDetail.isOk)
        assertNull(noDetail.detail)
        assertEquals("protected", branch(noDetail))
        assertEquals(branch(noDetail), branch(withDetail))
    }

    @Test
    fun `operation results, terminal run outcomes, and availability states stay distinct`() {
        val intersection = BenchmarkCode.START_OPERATION_RESULTS.intersect(BenchmarkCode.TERMINAL_RUN_OUTCOMES)
        assertTrue("Start operation results and terminal outcomes must be disjoint", intersection.isEmpty())
        assertTrue(BenchmarkCode.ALREADY_RUNNING in BenchmarkCode.START_OPERATION_RESULTS)
        assertTrue(BenchmarkCode.CONSENT_REQUIRED in BenchmarkCode.START_OPERATION_RESULTS)
        assertTrue(BenchmarkCode.UNAVAILABLE in BenchmarkCode.START_OPERATION_RESULTS)
        assertTrue(BenchmarkCode.FAILED in BenchmarkCode.TERMINAL_RUN_OUTCOMES)
        assertTrue(BenchmarkCode.CANCELLED in BenchmarkCode.TERMINAL_RUN_OUTCOMES)

        assertEquals(
            setOf(SimdCode.NOT_COMPILED_IN, SimdCode.NOT_SUPPORTED, SimdCode.BENCHMARK_REQUIRED),
            SimdCode.AVAILABILITY_STATES
        )
        assertFalse(SimdCode.UNKNOWN_PATH in SimdCode.AVAILABILITY_STATES)
    }

    @Test
    fun `atomicity policies are declared per domain`() {
        assertEquals(ApiAtomicityPolicy.ATOMIC_REJECT_ON_VALIDATION_FAILURE, ApiCodeDomain.WORLD_FILL.defaultAtomicity)
        assertEquals(ApiAtomicityPolicy.PER_CALL_ATOMIC, ApiCodeDomain.WORLDGEN_WRITER.defaultAtomicity)
        assertEquals(ApiAtomicityPolicy.ATOMIC_REJECT_ON_VALIDATION_FAILURE, ApiCodeDomain.WORLDGEN_PASS.defaultAtomicity)
        assertEquals(ApiAtomicityPolicy.ATOMIC_REJECT_ON_VALIDATION_FAILURE, ApiCodeDomain.SETTINGS.defaultAtomicity)
    }

    @Test
    fun `invariant violations and programming defects stay visible instead of becoming INTERNAL_ERROR`() {
        val expectedDefects: List<Throwable> = listOf(
            AssertionError("broken invariant"),
            IllegalStateException("impossible state"),
            IllegalArgumentException("programmer passed invalid internal arg"),
            NullPointerException("unexpected null"),
            IndexOutOfBoundsException("bad index"),
            ClassCastException("bad cast"),
            UnsupportedOperationException("unimplemented"),
            CancellationException("cancelled")
        )

        for (defect in expectedDefects) {
            try {
                runRecoverableApiCall {
                    throw defect
                }
                fail("Defect ${defect::class.simpleName} must propagate instead of converting to INTERNAL_ERROR")
            } catch (caught: Throwable) {
                assertSame(defect, caught)
            }
        }

        val recoverable = runRecoverableApiCall {
            throw IOException("transient storage hiccup")
        }
        assertEquals(ApiResultCode.INTERNAL_ERROR.code, recoverable.code)
        assertEquals("transient storage hiccup", recoverable.detail)
    }

    @Test
    fun `thread-local and worker-local result holders isolate concurrent threads without racing`() {
        val threadCount = 8
        val iterationsPerThread = 10_000
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(threadCount)
        val failures = AtomicInteger(0)
        val firstError = AtomicReference<String?>(null)
        val holders = arrayOfNulls<HotPathResultHolder>(threadCount)
        val assignedCodes = ApiCodeCatalog.ALL_CODES.take(threadCount).map { it.code }
        val executor = Executors.newFixedThreadPool(threadCount)

        try {
            for (t in 0 until threadCount) {
                val workerCode = assignedCodes[t]
                executor.submit {
                    try {
                        val holder = HotPathResultHolder.threadLocal()
                        holders[t] = holder
                        startGate.await()
                        for (i in 0 until iterationsPerThread) {
                            val expected = if (i % 2 == 0) workerCode else ApiResultCode.OK.code
                            holder.set(expected)
                            if (holder.code != expected) {
                                failures.incrementAndGet()
                                firstError.compareAndSet(null, "Thread $t saw ${holder.code} instead of $expected at iter $i")
                            }
                            val consumed = holder.consume()
                            if (consumed != expected || !holder.isOk) {
                                failures.incrementAndGet()
                                firstError.compareAndSet(null, "Thread $t consume=$consumed expected=$expected isOk=${holder.isOk}")
                            }
                        }
                    } catch (tErr: Throwable) {
                        failures.incrementAndGet()
                        firstError.compareAndSet(null, tErr.toString())
                    } finally {
                        doneGate.countDown()
                    }
                }
            }

            startGate.countDown()
            assertTrue("Workers timed out", doneGate.await(15, TimeUnit.SECONDS))
            assertEquals("Concurrent race detected: ${firstError.get()}", 0, failures.get())

            // Every worker thread must receive its own distinct holder instance
            for (i in 0 until threadCount) {
                for (j in i + 1 until threadCount) {
                    assertNotSame("Threads $i and $j must not share a HotPathResultHolder", holders[i], holders[j])
                }
            }
        } finally {
            executor.shutdownNow()
        }

        // Distinct worker-local holders are completely independent
        val workerA = HotPathResultHolder()
        val workerB = HotPathResultHolder()
        workerA.set(WorldgenWriterCode.BUDGET_EXCEEDED)
        workerB.set(WorldgenWriterCode.PROTECTED_BLOCK)
        assertEquals(WorldgenWriterCode.BUDGET_EXCEEDED.code, workerA.code)
        assertEquals(WorldgenWriterCode.PROTECTED_BLOCK.code, workerB.code)
        assertEquals(WorldgenWriterCode.BUDGET_EXCEEDED.code, workerA.toApiResult().code)
    }

    @Test
    fun `coroutine boundary requires consuming thread-local holder before yielding`() {
        val singleThreadDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try {
            runBlocking(singleThreadDispatcher) {
                // Correct contract: copy primitive Int before yielding.
                val taskASafe = async {
                    val holder = HotPathResultHolder.threadLocal()
                    holder.set(WorldgenWriterCode.PROTECTED_BLOCK)
                    val capturedBeforeYield: Int = holder.consume()
                    yield()
                    capturedBeforeYield
                }
                val taskBSafe = async {
                    val holder = HotPathResultHolder.threadLocal()
                    holder.set(WorldgenWriterCode.BUDGET_EXCEEDED)
                    val capturedBeforeYield: Int = holder.consume()
                    yield()
                    capturedBeforeYield
                }
                assertEquals(WorldgenWriterCode.PROTECTED_BLOCK.code, taskASafe.await())
                assertEquals(WorldgenWriterCode.BUDGET_EXCEEDED.code, taskBSafe.await())

                // Documented caller error: retaining the ThreadLocal holder across yield() lets another
                // coroutine running on the same thread overwrite holder.code before resume.
                val taskAUnsafe = async {
                    val holder = HotPathResultHolder.threadLocal()
                    holder.set(WorldgenWriterCode.PROTECTED_BLOCK)
                    yield()
                    holder.code
                }
                val taskBUnsafe = async {
                    val holder = HotPathResultHolder.threadLocal()
                    holder.set(WorldgenWriterCode.BUDGET_EXCEEDED)
                    yield()
                    holder.code
                }
                val observedByA = taskAUnsafe.await()
                val observedByB = taskBUnsafe.await()
                assertNotEquals(
                    "Demonstrates why callers must consume before yielding: task A's thread-local slot was overwritten",
                    WorldgenWriterCode.PROTECTED_BLOCK.code,
                    observedByA
                )
                assertEquals(WorldgenWriterCode.BUDGET_EXCEEDED.code, observedByA)
                assertEquals(WorldgenWriterCode.BUDGET_EXCEEDED.code, observedByB)
            }
        } finally {
            singleThreadDispatcher.close()
        }
    }
}
