package com.nitrous.tessellate.modding

import org.luaj.vm2.LuaError
import org.luaj.vm2.Varargs
import org.luaj.vm2.lib.OsLib

/**
 * Sandboxed `os` library for LuaKT (TDD-031 Section 2 & C-8).
 * - Exposes safe date/time helpers (`clock`, `date`, `difftime`, `time`, `setlocale`).
 * - Gates `os.exit()` behind capability `os.quit` and invokes [TessellateEngine.requestGracefulQuit].
 * - Disables unsafe OS shell/environment/filesystem primitives (`execute`, `getenv`, `remove`, `rename`, `tmpname`).
 */
class TessellateOsLib(
    private val hasOsQuit: () -> Boolean,
    private val onQuitRequested: () -> Unit
) : OsLib() {

    override fun exit(code: Int) {
        if (!hasOsQuit()) {
            throw LuaError("Permission Denied: ${ModCapabilities.OS_QUIT} required.")
        }
        onQuitRequested()
    }

    override fun execute(command: String?): Varargs {
        throw LuaError("Permission Denied: os.execute is disabled in sandbox.")
    }

    override fun getenv(varname: String?): String? {
        throw LuaError("Permission Denied: os.getenv is disabled in sandbox.")
    }

    override fun remove(filename: String?) {
        throw LuaError("Permission Denied: os.remove is disabled in sandbox.")
    }

    override fun rename(oldname: String?, newname: String?) {
        throw LuaError("Permission Denied: os.rename is disabled in sandbox.")
    }

    override fun tmpname(): String {
        throw LuaError("Permission Denied: os.tmpname is disabled in sandbox.")
    }
}
