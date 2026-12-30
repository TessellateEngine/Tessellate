package com.nitrous.tessellate.api

/**
 * Typed cold-path query result contract (TDD-035c §2.4 / forward-compatible with TDD-035d §2).
 *
 * - [Ok] carries the typed payload [value].
 * - [Err] carries the stable integer failure [code] and optional diagnostic [detail].
 *
 * Hot-path loops must use primitive out-parameters or bare integer return codes instead
 * of constructing [QueryResult] instances.
 */
sealed class QueryResult<out T> {
    data class Ok<out T>(val value: T) : QueryResult<T>() {
        val data: T get() = value
    }
    data class Err(val code: Int, val detail: String? = null) : QueryResult<Nothing>()

    val isOk: Boolean
        get() = this is Ok

    val isSuccess: Boolean
        get() = this is Ok

    val isErr: Boolean
        get() = this is Err

    val isFailure: Boolean
        get() = this is Err

    val valueOrNull: T?
        get() = (this as? Ok)?.value

    val errorCode: Int?
        get() = (this as? Err)?.code

    val errorDetail: String?
        get() = (this as? Err)?.detail

    companion object {
        fun <T> ok(value: T): QueryResult<T> = Ok(value)
        fun <T> success(data: T): QueryResult<T> = Ok(data)

        fun err(code: ApiCodedResult, detail: String? = null): QueryResult<Nothing> =
            Err(code.code, detail)

        fun err(code: Int, detail: String? = null): QueryResult<Nothing> =
            Err(code, detail)

        fun failure(code: ApiCodedResult, detail: String? = null): QueryResult<Nothing> =
            Err(code.code, detail)

        fun failure(code: Int, detail: String? = null): QueryResult<Nothing> =
            Err(code, detail)
    }
}

typealias QuerySuccess<T> = QueryResult.Ok<T>
typealias QueryFailure = QueryResult.Err
