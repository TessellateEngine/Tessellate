package com.nitrous.tessellate.modding

import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.Varargs
import org.luaj.vm2.lib.OsLib
import org.luaj.vm2.lib.ZeroArgFunction

/**
 * Sandboxed `os` library for LuaKT (TDD-031 Section 2 & C-8, expanded in TDD-032.5 Section 6.2).
 * - Exposes safe date/time helpers (`clock`, `date`, `difftime`, `time`, `setlocale`).
 * - Gates `os.exit()` behind capability `os.quit` and invokes [onQuitRequested].
 * - Gates `os.getInfo()` / `os.info()` behind capability `os.info.read` without exposing PII/device IDs/paths.
 * - Disables unsafe OS shell/environment/filesystem primitives (`execute`, `getenv`, `remove`, `rename`, `tmpname`).
 */
class TessellateOsLib(
    private val hasOsQuit: () -> Boolean,
    private val onQuitRequested: () -> Unit,
    private val hasOsInfoRead: () -> Boolean = { false },
    private val osInfoProvider: () -> LuaTable = { LuaTable() }
) : OsLib() {

    override fun call(modname: LuaValue, env: LuaValue): LuaValue {
        val osTable = super.call(modname, env).checktable()
        val infoFn = object : ZeroArgFunction() {
            override fun call(): LuaValue {
                if (!hasOsInfoRead()) {
                    throw PermissionDeniedLuaError("Permission Denied: ${ModCapabilities.OS_INFO_READ} required.")
                }
                return osInfoProvider()
            }
        }
        osTable.set("getInfo", infoFn)
        osTable.set("info", infoFn)
        return osTable
    }

    override fun exit(code: Int) {
        if (!hasOsQuit()) {
            throw PermissionDeniedLuaError("Permission Denied: ${ModCapabilities.OS_QUIT} required.")
        }
        onQuitRequested()
    }

    override fun execute(command: String?): Varargs {
        throw PermissionDeniedLuaError("Permission Denied: os.execute is disabled in sandbox.")
    }

    override fun getenv(varname: String?): String? {
        throw PermissionDeniedLuaError("Permission Denied: os.getenv is disabled in sandbox.")
    }

    override fun remove(filename: String?) {
        throw PermissionDeniedLuaError("Permission Denied: os.remove is disabled in sandbox.")
    }

    override fun rename(oldname: String?, newname: String?) {
        throw PermissionDeniedLuaError("Permission Denied: os.rename is disabled in sandbox.")
    }

    override fun tmpname(): String {
        throw PermissionDeniedLuaError("Permission Denied: os.tmpname is disabled in sandbox.")
    }
}
