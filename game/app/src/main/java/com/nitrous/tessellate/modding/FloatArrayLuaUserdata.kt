package com.nitrous.tessellate.modding

import org.luaj.vm2.LuaError
import org.luaj.vm2.LuaUserdata
import org.luaj.vm2.LuaValue
import org.luaj.vm2.lib.ZeroArgFunction

/**
 * Native `FloatArray`-backed Lua userdata bridge for Tier 3 audio mixer extensions (TDD-033.5 Part E2).
 *
 * Exposes zero-copy read/write access directly against the backing [FloatArray] using standard
 * 1-based Lua indexing (`buf[1]` .. `buf[#buf]`), avoiding per-block table allocation/copying.
 */
class FloatArrayLuaUserdata(
    var array: FloatArray,
    var activeLength: Int = array.size
) : LuaUserdata(array) {

    fun rebind(nextArray: FloatArray, nextLength: Int) {
        array = nextArray
        activeLength = nextLength.coerceIn(0, nextArray.size)
        m_instance = nextArray
    }

    override fun len(): LuaValue = LuaValue.valueOf(activeLength)

    override fun rawlen(): Int = activeLength

    override fun get(key: LuaValue): LuaValue {
        if (key.isinttype()) {
            val idx = key.toint() - 1
            if (idx < 0 || idx >= activeLength) return LuaValue.NIL
            return LuaValue.valueOf(array[idx].toDouble())
        }
        return when (key.optjstring(null)) {
            "len", "length", "size" -> lengthFn
            else -> LuaValue.NIL
        }
    }

    override fun set(key: LuaValue, value: LuaValue) {
        if (!key.isinttype()) {
            throw LuaError("FloatArray buffer only supports numeric 1-based indices.")
        }
        val idx = key.toint() - 1
        if (idx < 0 || idx >= activeLength) {
            throw LuaError("FloatArray index out of bounds: ${key.toint()} (length $activeLength).")
        }
        val d = value.checkdouble()
        array[idx] = if (d.isFinite()) d.toFloat() else 0.0f
    }

    override fun typename(): String = "floatarray"

    private val lengthFn = object : ZeroArgFunction() {
        override fun call(): LuaValue = LuaValue.valueOf(activeLength)
    }
}
