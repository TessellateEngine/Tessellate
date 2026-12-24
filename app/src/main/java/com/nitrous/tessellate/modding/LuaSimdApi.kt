package com.nitrous.tessellate.modding

import com.nitrous.tessellate.api.ApiResult
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.QueryResult
import com.nitrous.tessellate.api.SimdCode
import com.nitrous.tessellate.simd.SimdDispatcher
import com.nitrous.tessellate.simd.SimdKernelCapability
import com.nitrous.tessellate.simd.SimdPath
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.Varargs
import org.luaj.vm2.lib.VarArgFunction

/**
 * Lowercase Lua `simd` API bridge (TDD-035d §3.2 & §4).
 *
 * - `simd.getCapability(path?)` -> `QueryResult` table `{ ok, code, data, detail }`
 * - `simd.enable(path?)` -> `ApiResult` table `{ ok, code, detail }`
 * - `simd.disable(path?)` -> `ApiResult` table `{ ok, code, detail }`
 */
object LuaSimdApi {

    fun buildTable(): LuaTable {
        val table = LuaTable()

        table.set("getCapability", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                if (args.narg() >= 1 && !args.arg1().isnil()) {
                    val raw = args.arg1().tojstring()
                    val path = SimdPath.fromWireId(raw)
                        ?: return queryErr(SimdCode.UNKNOWN_PATH.code, "Unknown SIMD path '$raw'.")
                    val res = SimdDispatcher.getCapability(path)
                    return when (res) {
                        is QueryResult.Ok -> queryOk(capToLua(res.value))
                        is QueryResult.Err -> queryErr(res.code, res.detail)
                    }
                }
                val all = (SimdDispatcher.getAllCapabilities() as QueryResult.Ok).value
                val map = LuaTable()
                for (cap in all) {
                    map.set(cap.path.wireId, capToLua(cap))
                }
                return queryOk(map)
            }
        })

        table.set("enable", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                if (args.narg() >= 1 && !args.arg1().isnil()) {
                    val raw = args.arg1().tojstring()
                    val path = SimdPath.fromWireId(raw)
                        ?: return apiResultToLua(ApiResult.of(SimdCode.UNKNOWN_PATH, "Unknown SIMD path '$raw'."))
                    return apiResultToLua(SimdDispatcher.enable(path))
                }
                return apiResultToLua(SimdDispatcher.enable(null))
            }
        })

        table.set("disable", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                if (args.narg() >= 1 && !args.arg1().isnil()) {
                    val raw = args.arg1().tojstring()
                    val path = SimdPath.fromWireId(raw)
                        ?: return apiResultToLua(ApiResult.of(SimdCode.UNKNOWN_PATH, "Unknown SIMD path '$raw'."))
                    return apiResultToLua(SimdDispatcher.disable(path))
                }
                return apiResultToLua(SimdDispatcher.disable(null))
            }
        })

        return table
    }

    private fun capToLua(cap: SimdKernelCapability): LuaTable {
        val tbl = LuaTable()
        tbl.set("path", LuaValue.valueOf(cap.path.wireId))
        tbl.set("compiledIn", LuaValue.valueOf(cap.compiledIn))
        tbl.set("deviceSupports", LuaValue.valueOf(cap.deviceSupports))
        tbl.set("available", LuaValue.valueOf(cap.isAvailable))
        tbl.set("cpuRequirement", LuaValue.valueOf(cap.cpuRequirement))
        tbl.set("enabled", LuaValue.valueOf(SimdDispatcher.isPathEnabled(cap.path)))
        tbl.set("active", LuaValue.valueOf(SimdDispatcher.isPathActive(cap.path)))
        tbl.set("deferred", LuaValue.valueOf(cap.path.isDeferred))
        cap.reason?.let { tbl.set("reason", LuaValue.valueOf(it)) }
        return tbl
    }

    private fun apiResultToLua(res: ApiResult): LuaTable {
        val tbl = LuaTable()
        tbl.set("ok", LuaValue.valueOf(res.isOk))
        tbl.set("code", LuaValue.valueOf(res.code))
        res.detail?.let { tbl.set("detail", LuaValue.valueOf(it)) }
        return tbl
    }

    private fun queryOk(data: LuaValue): LuaTable {
        val tbl = LuaTable()
        tbl.set("ok", LuaValue.TRUE)
        tbl.set("code", LuaValue.valueOf(ApiResultCode.OK.code))
        tbl.set("data", data)
        return tbl
    }

    private fun queryErr(code: Int, detail: String?): LuaTable {
        val tbl = LuaTable()
        tbl.set("ok", LuaValue.FALSE)
        tbl.set("code", LuaValue.valueOf(code))
        detail?.let { tbl.set("detail", LuaValue.valueOf(it)) }
        return tbl
    }
}
