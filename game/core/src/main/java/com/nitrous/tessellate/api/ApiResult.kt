package com.nitrous.tessellate.api

import kotlin.coroutines.cancellation.CancellationException

/**
 * Common marker interface implemented by [ApiResultCode] and every TDD-035a domain enum.
 * Exposes the stable integer [code] shared identically between Kotlin and Lua.
 */
sealed interface ApiCodedResult {
    val code: Int
}

/**
 * Shared cold-path API result contract for TDD-035a through TDD-035f.
 *
 * - [code] is the stable branching key. Modders switch on it; Kotlin and Lua read the same int.
 * - [detail] is diagnostic only. Never required for programmatic branching and may change without notice.
 * - Expected failures (validation, permission, bounds) become codes rather than exceptions.
 * - Invariant violations and programming defects stay visible and are never silently converted
 *   into [ApiResultCode.INTERNAL_ERROR].
 *
 * Hot paths (tick loops, meshing, audio, per-block callbacks) must NOT construct [ApiResult];
 * use [HotPathResultHolder] instead.
 */
data class ApiResult(
    val code: Int,
    val detail: String? = null
) {
    /** True when [code] equals [ApiResultCode.OK]'s numeric value, independent of [detail]. */
    val isOk: Boolean
        get() = code == ApiResultCode.OK.code

    companion object {
        /** Shared zero-allocation success instance when no diagnostic [detail] is attached. */
        @JvmField
        val OK: ApiResult = ApiResult(ApiResultCode.OK.code, null)

        fun ok(detail: String? = null): ApiResult =
            if (detail == null) OK else ApiResult(ApiResultCode.OK.code, detail)

        fun of(result: ApiCodedResult, detail: String? = null): ApiResult =
            if (result.code == ApiResultCode.OK.code && detail == null) OK else ApiResult(result.code, detail)

        fun of(code: Int, detail: String? = null): ApiResult =
            if (code == ApiResultCode.OK.code && detail == null) OK else ApiResult(code, detail)
    }
}

/**
 * Common API result codes shared across all TDD-035 domains.
 * Numeric assignments are permanent contract values.
 */
enum class ApiResultCode(override val code: Int) : ApiCodedResult {
    OK(0),
    NO_PERMISSION(1),
    INVALID_ARGUMENT(2),
    INTERNAL_ERROR(3)
}

/**
 * Settings API domain codes (reserved range 100–199).
 */
enum class SettingsCode(override val code: Int) : ApiCodedResult {
    INVALID_TAB(100),
    INVALID_SECTION(101),
    INVALID_SETTING(102),
    DUPLICATE_ID(103),
    OWNER_MISMATCH(104),
    ISLAND_NOT_FOUND(105),
    SETTING_NOT_FOUND(106),
    SECTION_NOT_FOUND(107)
}

/**
 * Worldgen pass registration domain codes (reserved range 200–299).
 * Coordinate and budget violations belong to [WorldgenWriterCode] (300–399), not registration time.
 */
enum class WorldgenPassCode(override val code: Int) : ApiCodedResult {
    INVALID_STAGE(200),
    INVALID_VERB(201),
    INVALID_PASS_ID(202),
    DUPLICATE_PASS_ID(203),
    PASS_NOT_FOUND(204),
    OWNER_MISMATCH(205),
    ORDERING_CONFLICT(206),
    ORDERING_CYCLE(207)
}

/**
 * Worldgen writer execution domain codes (reserved range 300–399).
 * Bulk writer calls are per-call atomic.
 */
enum class WorldgenWriterCode(override val code: Int) : ApiCodedResult {
    INVALID_BLOCK(300),
    OUT_OF_BOUNDS(301),
    BUDGET_EXCEEDED(302),
    PROTECTED_BLOCK(303),
    EXCLUDED_BLOCK(304),
    READ_ONLY(305)
}

/**
 * World fill domain codes (reserved range 400–499).
 * Failure atomicity: [PROTECTED_REGION] and validation failures reject the entire fill with zero writes.
 */
enum class WorldFillCode(override val code: Int) : ApiCodedResult {
    OUT_OF_BOUNDS(400),
    TOO_LARGE(401),
    INVALID_BLOCK(402),
    INVALID_SHAPE(403),
    INVALID_REPLACE(404),
    PROTECTED_REGION(405),
    BUDGET_EXCEEDED(406)
}

/**
 * Benchmark domain codes (reserved range 500–599).
 *
 * Operation results vs terminal run outcomes:
 * - [ALREADY_RUNNING], [CONSENT_REQUIRED], [UNAVAILABLE] are **operation results** returned by start.
 * - [FAILED], [CANCELLED] are **terminal run outcomes** reported via benchmark state, never by start.
 */
enum class BenchmarkCode(override val code: Int) : ApiCodedResult {
    ALREADY_RUNNING(500),
    CONSENT_REQUIRED(501),
    UNAVAILABLE(502),
    FAILED(503),
    CANCELLED(504),
    NO_PATHS(505);

    companion object {
        val START_OPERATION_RESULTS: Set<BenchmarkCode> = setOf(
            ALREADY_RUNNING,
            CONSENT_REQUIRED,
            UNAVAILABLE
        )

        val TERMINAL_RUN_OUTCOMES: Set<BenchmarkCode> = setOf(
            FAILED,
            CANCELLED
        )
    }
}

/**
 * SIMD kernel domain codes (reserved range 600–699).
 *
 * Availability states vs failed invocations:
 * - [NOT_COMPILED_IN], [NOT_SUPPORTED], [BENCHMARK_REQUIRED] are **availability states**.
 */
enum class SimdCode(override val code: Int) : ApiCodedResult {
    NOT_COMPILED_IN(600),
    NOT_SUPPORTED(601),
    BENCHMARK_REQUIRED(602),
    UNKNOWN_PATH(603);

    companion object {
        val AVAILABILITY_STATES: Set<SimdCode> = setOf(
            NOT_COMPILED_IN,
            NOT_SUPPORTED,
            BENCHMARK_REQUIRED
        )
    }
}

/**
 * Addon cross-mod domain codes (reserved range 700–799).
 */
enum class AddonCode(override val code: Int) : ApiCodedResult {
    TARGET_NOT_LOADED(700),
    TARGET_MISMATCH(701),
    TARGET_GRANT_INACTIVE(702),
    OWNER_MISMATCH(703),
    RESOURCE_NOT_FOUND(704),
    HOOK_NOT_DECLARED(705),
    TARGET_INCOMPATIBLE(706)
}

/**
 * Mod query domain codes (reserved range 800–899).
 * `mod.isLoaded` and `mod.getLoadedMods` are Normal tier and ungated.
 */
enum class ModQueryCode(override val code: Int) : ApiCodedResult {
    INVALID_MOD_ID(800)
}

/**
 * Engine control domain codes (reserved range 900–999).
 * Engine-gated; mods do not normally reach these.
 */
enum class EngineControlCode(override val code: Int) : ApiCodedResult {
    INVALID_MODE(900),
    INVALID_THRESHOLD(901),
    INVALID_TICK_RATE(902)
}

/**
 * Failure atomicity policies declared by TDD-035 API domains.
 */
enum class ApiAtomicityPolicy {
    /** Any validation failure rejects the entire batch; nothing is written. */
    ATOMIC_REJECT_ON_VALIDATION_FAILURE,

    /** Each individual call is atomic; a pass issuing multiple calls receives one result per call. */
    PER_CALL_ATOMIC,

    /** Per-element results are returned only where explicitly documented by the API part. */
    PER_ELEMENT_EXPLICIT
}

/**
 * Reserved code-space table metadata for TDD-035a domains.
 */
enum class ApiCodeDomain(
    val domainName: String,
    val reservedRange: IntRange,
    val defaultAtomicity: ApiAtomicityPolicy,
    val entries: List<ApiCodedResult>
) {
    COMMON("common", 0..99, ApiAtomicityPolicy.ATOMIC_REJECT_ON_VALIDATION_FAILURE, ApiResultCode.entries),
    SETTINGS("settings", 100..199, ApiAtomicityPolicy.ATOMIC_REJECT_ON_VALIDATION_FAILURE, SettingsCode.entries),
    WORLDGEN_PASS("worldgen_pass", 200..299, ApiAtomicityPolicy.ATOMIC_REJECT_ON_VALIDATION_FAILURE, WorldgenPassCode.entries),
    WORLDGEN_WRITER("worldgen_writer", 300..399, ApiAtomicityPolicy.PER_CALL_ATOMIC, WorldgenWriterCode.entries),
    WORLD_FILL("world_fill", 400..499, ApiAtomicityPolicy.ATOMIC_REJECT_ON_VALIDATION_FAILURE, WorldFillCode.entries),
    BENCHMARK("benchmark", 500..599, ApiAtomicityPolicy.ATOMIC_REJECT_ON_VALIDATION_FAILURE, BenchmarkCode.entries),
    SIMD("simd", 600..699, ApiAtomicityPolicy.ATOMIC_REJECT_ON_VALIDATION_FAILURE, SimdCode.entries),
    ADDON("addon", 700..799, ApiAtomicityPolicy.ATOMIC_REJECT_ON_VALIDATION_FAILURE, AddonCode.entries),
    MOD_QUERY("mod_query", 800..899, ApiAtomicityPolicy.ATOMIC_REJECT_ON_VALIDATION_FAILURE, ModQueryCode.entries),
    ENGINE_CONTROL("engine_control", 900..999, ApiAtomicityPolicy.ATOMIC_REJECT_ON_VALIDATION_FAILURE, EngineControlCode.entries)
}

/**
 * Single source of truth enumerating all TDD-035a codes across every domain table.
 */
object ApiCodeCatalog {
    val ALL_DOMAINS: List<ApiCodeDomain> = ApiCodeDomain.entries

    val ALL_CODES: List<ApiCodedResult> = ALL_DOMAINS.flatMap { it.entries }

    private val domainByCode: Map<Int, ApiCodeDomain> = buildMap {
        for (domain in ALL_DOMAINS) {
            for (entry in domain.entries) {
                put(entry.code, domain)
            }
        }
    }

    private val entryByCode: Map<Int, ApiCodedResult> = ALL_CODES.associateBy { it.code }

    fun entryFor(code: Int): ApiCodedResult? = entryByCode[code]

    fun domainFor(code: Int): ApiCodeDomain? = domainByCode[code]

    fun isKnownCode(code: Int): Boolean = entryByCode.containsKey(code)

    /** Diagnostic symbol name (e.g., `"PROTECTED_REGION"`) or `null` if unknown. */
    fun nameFor(code: Int): String? = (entryByCode[code] as? Enum<*>)?.name
}

/**
 * Cold-path helper that maps recoverable internal subsystem failures to [ApiResultCode.INTERNAL_ERROR]
 * (or a caller-supplied mapping) while keeping invariant violations, programming defects, and
 * coroutine cancellations completely visible.
 */
inline fun runRecoverableApiCall(
    onRecoverableFailure: (Exception) -> ApiResult = { e ->
        ApiResult(ApiResultCode.INTERNAL_ERROR.code, e.message)
    },
    block: () -> ApiResult
): ApiResult {
    return try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: IllegalStateException) {
        throw e
    } catch (e: IllegalArgumentException) {
        throw e
    } catch (e: NullPointerException) {
        throw e
    } catch (e: IndexOutOfBoundsException) {
        throw e
    } catch (e: ClassCastException) {
        throw e
    } catch (e: UnsupportedOperationException) {
        throw e
    } catch (e: Exception) {
        onRecoverableFailure(e)
    }
}
