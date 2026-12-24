package com.nitrous.tessellate.api

/**
 * Pre-allocated, mutable primitive result holder for zero-allocation hot paths (TDD-035a §2.4).
 *
 * Ownership rules:
 * - A worker thread (meshing worker, audio thread, tick thread) owns its own [HotPathResultHolder]
 *   instance, or uses [threadLocal] for thread-local ownership.
 * - Globally shared mutable result holders are prohibited.
 * - Writing or reading [code] allocates nothing. Cold-path callers may materialize an [ApiResult]
 *   via [toApiResult] only when crossing out of the hot path (e.g., returning to Lua).
 *
 * **Coroutine boundary contract:**
 * Thread-local storage and coroutine execution are NOT equivalent. A [threadLocal] holder belongs
 * to the executing thread, not the logical coroutine. Callers MUST copy [code] into a local
 * primitive `Int` **before** yielding, suspending, or transferring execution. A worker-local
 * holder must NOT be retained across asynchronous boundaries, because another task scheduled on
 * the same thread may overwrite [code] while the first coroutine is suspended.
 */
class HotPathResultHolder {
    /** Primitive result code matching [ApiResultCode] or any domain enum integer value. */
    @JvmField
    var code: Int = ApiResultCode.OK.code

    /** True when [code] equals [ApiResultCode.OK]'s numeric value. */
    val isOk: Boolean
        get() = code == ApiResultCode.OK.code

    /** Records [resultCode] with zero allocations. */
    fun set(resultCode: Int) {
        code = resultCode
    }

    /** Records [result]'s integer code with zero allocations. */
    fun set(result: ApiCodedResult) {
        code = result.code
    }

    /** Resets [code] to [ApiResultCode.OK] with zero allocations. */
    fun setOk() {
        code = ApiResultCode.OK.code
    }

    /**
     * Reads [code] and resets the holder back to [ApiResultCode.OK] so callers can immediately
     * capture the value into a local `Int` before leaving the current synchronous frame or suspending.
     */
    fun consume(): Int {
        val captured = code
        code = ApiResultCode.OK.code
        return captured
    }

    /**
     * Cold-path conversion to [ApiResult]. Do NOT call inside tick, meshing, audio, or block callbacks.
     */
    fun toApiResult(detail: String? = null): ApiResult = ApiResult.of(code, detail)

    companion object {
        private val threadLocalHolder: ThreadLocal<HotPathResultHolder> =
            object : ThreadLocal<HotPathResultHolder>() {
                override fun initialValue(): HotPathResultHolder = HotPathResultHolder()
            }

        /**
         * Returns the calling thread's dedicated [HotPathResultHolder].
         *
         * Callers running inside coroutines MUST read [code] (or call [consume]) into a local `Int`
         * before any suspension point.
         */
        fun threadLocal(): HotPathResultHolder = threadLocalHolder.get()
    }
}
