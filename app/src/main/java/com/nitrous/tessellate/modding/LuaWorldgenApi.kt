package com.nitrous.tessellate.modding

import com.nitrous.tessellate.api.ApiResult
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.QueryResult
import com.nitrous.tessellate.api.WorldgenPassCode
import com.nitrous.tessellate.api.WorldgenWriterCode
import com.nitrous.tessellate.worldgen.WorldgenBulkWriter
import com.nitrous.tessellate.worldgen.WorldgenPipelineManager
import com.nitrous.tessellate.worldgen.WorldgenStage
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.Varargs
import org.luaj.vm2.lib.OneArgFunction
import org.luaj.vm2.lib.TwoArgFunction
import org.luaj.vm2.lib.VarArgFunction

/**
 * Lowercase Lua `worldgen` API bridge for TDD-035c.
 *
 * - Pass registration/ordering calls return `{ code, ok, detail }` (`ApiResult`).
 * - Query calls return `{ ok, code, data, detail }` (`QueryResult`).
 * - Hot-path writer calls (`writeBlock`, `writeBlocks`, `writeRegion`) return a bare integer code
 *   (no `ApiResult` table allocation per write).
 */
object LuaWorldgenApi {

    fun buildTable(
        modId: String,
        pipelineManager: WorldgenPipelineManager,
        activeWriterProvider: () -> WorldgenBulkWriter?,
        hasCapability: (String) -> Boolean,
        activeVerbIsModify: () -> Boolean = { true }
    ): LuaTable {
        val table = LuaTable()

        table.set("registerPass", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!arg.isstring()) {
                    return apiResultToLua(
                        ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "worldgen.registerPass expects a JSON string.")
                    )
                }
                val res = pipelineManager.registerPassFromJson(
                    callerModId = modId,
                    passJson = arg.tojstring(),
                    hasPassRegisterCap = { hasCapability(ModCapabilities.WORLDGEN_PASS_REGISTER) },
                    hasOrderDeclareCap = { hasCapability(ModCapabilities.WORLDGEN_ORDER_DECLARE) }
                )
                return apiResultToLua(res)
            }
        })

        table.set("removePass", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!arg.isstring()) {
                    return apiResultToLua(
                        ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "worldgen.removePass expects a passId string.")
                    )
                }
                val res = pipelineManager.removePass(
                    callerModId = modId,
                    passId = arg.tojstring(),
                    hasCrossModCap = { hasCapability(ModCapabilities.WORLDGEN_PASS_CROSS_MOD) }
                )
                return apiResultToLua(res)
            }
        })

        table.set("listPasses", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                val stage = parseOptionalStage(args)
                    ?: if (args.narg() >= 1 && !args.arg1().isnil()) {
                        return queryErrorToLua(WorldgenPassCode.INVALID_STAGE.code, "Unknown stage '${args.arg1().tojstring()}'.")
                    } else null
                val res = pipelineManager.listPasses(stage)
                return when (res) {
                    is QueryResult.Err -> queryErrorToLua(res.code, res.detail)
                    is QueryResult.Ok -> {
                        val arr = LuaTable()
                        for ((idx, info) in res.value.withIndex()) {
                            val row = LuaTable()
                            row.set("id", LuaValue.valueOf(info.id))
                            row.set("ownerModId", LuaValue.valueOf(info.ownerModId))
                            row.set("stage", LuaValue.valueOf(info.stage.wireName))
                            row.set("verb", LuaValue.valueOf(info.verb.wireName))
                            row.set("before", stringListToLua(info.before))
                            row.set("after", stringListToLua(info.after))
                            row.set("onlyBlocks", stringListToLua(info.onlyBlocks.toList()))
                            row.set("exceptBlocks", stringListToLua(info.exceptBlocks.toList()))
                            row.set("forceStructures", LuaValue.valueOf(info.forceStructures))
                            arr.set(idx + 1, row)
                        }
                        queryOkToLua(arr)
                    }
                }
            }
        })

        table.set("setOrdering", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                if (!arg1.isstring() || !arg2.istable()) {
                    return apiResultToLua(
                        ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "worldgen.setOrdering expects (passId, optionsTable).")
                    )
                }
                val opts = arg2.checktable()
                val before = readLuaStringList(opts.get("before"))
                val after = readLuaStringList(opts.get("after"))
                val res = pipelineManager.setOrdering(
                    callerModId = modId,
                    passId = arg1.tojstring(),
                    before = before,
                    after = after,
                    hasOrderDeclareCap = { hasCapability(ModCapabilities.WORLDGEN_ORDER_DECLARE) },
                    hasCrossModCap = { hasCapability(ModCapabilities.WORLDGEN_PASS_CROSS_MOD) }
                )
                return apiResultToLua(res)
            }
        })

        table.set("getOrdering", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "worldgen.getOrdering expects a passId string.")
                }
                val res = pipelineManager.getOrdering(arg.tojstring(), callerModId = modId)
                return when (res) {
                    is QueryResult.Err -> queryErrorToLua(res.code, res.detail)
                    is QueryResult.Ok -> {
                        val row = LuaTable()
                        row.set("passId", LuaValue.valueOf(res.value.passId))
                        row.set("stage", LuaValue.valueOf(res.value.stage.wireName))
                        row.set("before", stringListToLua(res.value.before))
                        row.set("after", stringListToLua(res.value.after))
                        row.set("usesSlotFallback", LuaValue.valueOf(res.value.usesSlotFallback))
                        queryOkToLua(row)
                    }
                }
            }
        })

        table.set("getCompatConflicts", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                val stage = parseOptionalStage(args)
                    ?: if (args.narg() >= 1 && !args.arg1().isnil()) {
                        return queryErrorToLua(WorldgenPassCode.INVALID_STAGE.code, "Unknown stage '${args.arg1().tojstring()}'.")
                    } else null
                val res = pipelineManager.getCompatConflicts(stage)
                return when (res) {
                    is QueryResult.Err -> queryErrorToLua(res.code, res.detail)
                    is QueryResult.Ok -> {
                        val arr = LuaTable()
                        for ((idx, c) in res.value.withIndex()) {
                            val row = LuaTable()
                            row.set("stage", LuaValue.valueOf(c.stage.wireName))
                            row.set("code", LuaValue.valueOf(c.code.code))
                            row.set("passIds", stringListToLua(c.passIds))
                            row.set("detail", LuaValue.valueOf(c.detail))
                            arr.set(idx + 1, row)
                        }
                        queryOkToLua(arr)
                    }
                }
            }
        })

        // Hot-path writer: returns bare Int code (zero ApiResult table allocation)
        table.set("writeBlock", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                if (!hasWriteCap(hasCapability, activeVerbIsModify())) {
                    return LuaValue.valueOf(ApiResultCode.NO_PERMISSION.code)
                }
                val writer = activeWriterProvider()
                    ?: return LuaValue.valueOf(ApiResultCode.INTERNAL_ERROR.code)
                if (args.narg() < 4 || !args.arg(4).isstring()) {
                    return LuaValue.valueOf(WorldgenWriterCode.INVALID_BLOCK.code)
                }
                val code = writer.writeBlockByName(
                    wx = args.checklong(1),
                    wy = args.checklong(2),
                    wz = args.checklong(3),
                    blockId = args.checkjstring(4)
                )
                return LuaValue.valueOf(code)
            }
        })

        // Hot-path batch writer: resolves unique string IDs once into ShortArray + primitive IntArrays
        table.set("writeBlocks", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                if (!hasWriteCap(hasCapability, activeVerbIsModify())) {
                    return LuaValue.valueOf(ApiResultCode.NO_PERMISSION.code)
                }
                val writer = activeWriterProvider()
                    ?: return LuaValue.valueOf(ApiResultCode.INTERNAL_ERROR.code)
                if (args.narg() < 4 || !args.arg(1).istable() || !args.arg(2).istable() || !args.arg(3).istable() || !args.arg(4).istable()) {
                    return LuaValue.valueOf(ApiResultCode.INVALID_ARGUMENT.code)
                }
                val xsTbl = args.checktable(1)
                val ysTbl = args.checktable(2)
                val zsTbl = args.checktable(3)
                val idsTbl = args.checktable(4)
                val count = xsTbl.length()
                if (ysTbl.length() != count || zsTbl.length() != count || idsTbl.length() != count) {
                    return LuaValue.valueOf(ApiResultCode.INVALID_ARGUMENT.code)
                }
                val xs = IntArray(count)
                val ys = IntArray(count)
                val zs = IntArray(count)
                val shortIds = ShortArray(count)
                val idCache = HashMap<String, Short>(8)
                for (i in 0 until count) {
                    val li = i + 1
                    xs[i] = xsTbl.get(li).toint()
                    ys[i] = ysTbl.get(li).toint()
                    zs[i] = zsTbl.get(li).toint()
                    val name = idsTbl.get(li).tojstring()
                    val resolved = idCache.getOrPut(name) { writer.resolveBlockShortId(name) }
                    shortIds[i] = resolved
                }
                return LuaValue.valueOf(writer.writeBlocks(xs, ys, zs, shortIds))
            }
        })

        // Hot-path region fill writer: returns bare Int code
        table.set("writeRegion", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                if (!hasWriteCap(hasCapability, activeVerbIsModify())) {
                    return LuaValue.valueOf(ApiResultCode.NO_PERMISSION.code)
                }
                val writer = activeWriterProvider()
                    ?: return LuaValue.valueOf(ApiResultCode.INTERNAL_ERROR.code)
                if (args.narg() < 7 || !args.arg(7).isstring()) {
                    return LuaValue.valueOf(WorldgenWriterCode.INVALID_BLOCK.code)
                }
                val shortId = writer.resolveBlockShortId(args.checkjstring(7))
                val code = writer.writeRegion(
                    x0 = args.checklong(1),
                    y0 = args.checklong(2),
                    z0 = args.checklong(3),
                    x1 = args.checklong(4),
                    y1 = args.checklong(5),
                    z1 = args.checklong(6),
                    blockId = shortId
                )
                return LuaValue.valueOf(code)
            }
        })

        table.set("getBlock", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                if (!hasCapability(ModCapabilities.WORLDGEN_READ)) {
                    return queryErrorToLua(ApiResultCode.NO_PERMISSION.code, "Capability 'worldgen.read' required.")
                }
                val writer = activeWriterProvider()
                    ?: return queryErrorToLua(ApiResultCode.INTERNAL_ERROR.code, "No active worldgen writer.")
                if (args.narg() < 3) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "worldgen.getBlock expects (x, y, z).")
                }
                val res = writer.getBlock(args.checklong(1), args.checklong(2), args.checklong(3))
                return when (res) {
                    is QueryResult.Err -> queryErrorToLua(res.code, res.detail)
                    is QueryResult.Ok -> {
                        val b = res.value
                        val row = LuaTable()
                        row.set("x", LuaValue.valueOf(b.x.toDouble()))
                        row.set("y", LuaValue.valueOf(b.y.toDouble()))
                        row.set("z", LuaValue.valueOf(b.z.toDouble()))
                        row.set("blockId", LuaValue.valueOf(b.blockId))
                        row.set("numericId", LuaValue.valueOf(b.numericId.toInt()))
                        row.set("isStructure", LuaValue.valueOf(b.isStructure))
                        row.set("isProtected", LuaValue.valueOf(b.isProtected))
                        queryOkToLua(row)
                    }
                }
            }
        })

        // Hot-path out-param query (TDD-035d §2.1–§2.3): caller supplies reusable table, returns bare Int code
        val hotOut = com.nitrous.tessellate.worldgen.WorldgenBulkWriter.BlockQueryOut()
        table.set("getBlockOut", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                if (!hasCapability(ModCapabilities.WORLDGEN_READ)) {
                    return LuaValue.valueOf(ApiResultCode.NO_PERMISSION.code)
                }
                val writer = activeWriterProvider()
                    ?: return LuaValue.valueOf(ApiResultCode.INTERNAL_ERROR.code)
                if (args.narg() < 4 || !args.arg(4).istable()) {
                    return LuaValue.valueOf(ApiResultCode.INVALID_ARGUMENT.code)
                }
                val code = writer.getBlock(args.checklong(1), args.checklong(2), args.checklong(3), hotOut)
                if (code == 0) {
                    val outTbl = args.checktable(4)
                    outTbl.set("x", LuaValue.valueOf(hotOut.x.toDouble()))
                    outTbl.set("y", LuaValue.valueOf(hotOut.y.toDouble()))
                    outTbl.set("z", LuaValue.valueOf(hotOut.z.toDouble()))
                    outTbl.set("blockId", LuaValue.valueOf(hotOut.blockId))
                    outTbl.set("numericId", LuaValue.valueOf(hotOut.numericId.toInt()))
                    outTbl.set("isStructure", LuaValue.valueOf(hotOut.isStructure))
                    outTbl.set("isProtected", LuaValue.valueOf(hotOut.isProtected))
                }
                return LuaValue.valueOf(code)
            }
        })

        return table
    }

    private fun hasWriteCap(hasCapability: (String) -> Boolean, isModify: Boolean): Boolean {
        return if (isModify) {
            hasCapability(ModCapabilities.WORLDGEN_WRITE_MODIFY)
        } else {
            hasCapability(ModCapabilities.WORLDGEN_WRITE_CREATE)
        }
    }

    private fun parseOptionalStage(args: Varargs): WorldgenStage? {
        if (args.narg() < 1 || args.arg1().isnil()) return null
        return WorldgenStage.fromWireName(args.arg1().tojstring())
    }

    private fun readLuaStringList(value: LuaValue): List<String> {
        if (!value.istable()) return emptyList()
        val tbl = value.checktable()
        val len = tbl.length()
        val out = ArrayList<String>(len)
        for (i in 1..len) {
            val item = tbl.get(i)
            if (item.isstring()) out.add(item.tojstring())
        }
        return out
    }

    private fun stringListToLua(values: List<String>): LuaTable {
        val tbl = LuaTable()
        for ((idx, s) in values.withIndex()) {
            tbl.set(idx + 1, LuaValue.valueOf(s))
        }
        return tbl
    }

    private fun apiResultToLua(result: ApiResult): LuaTable {
        val out = LuaTable()
        out.set("code", LuaValue.valueOf(result.code))
        out.set("ok", LuaValue.valueOf(result.isOk))
        if (result.detail != null) {
            out.set("detail", LuaValue.valueOf(result.detail))
        }
        return out
    }

    private fun queryOkToLua(data: LuaValue): LuaTable {
        val out = LuaTable()
        out.set("ok", LuaValue.TRUE)
        out.set("code", LuaValue.valueOf(ApiResultCode.OK.code))
        out.set("data", data)
        return out
    }

    private fun queryErrorToLua(code: Int, detail: String?): LuaTable {
        val out = LuaTable()
        out.set("ok", LuaValue.FALSE)
        out.set("code", LuaValue.valueOf(code))
        if (detail != null) {
            out.set("detail", LuaValue.valueOf(detail))
        }
        return out
    }
}
