package com.nitrous.tessellate.modding

import org.luaj.vm2.LuaError
import org.luaj.vm2.LuaString
import org.luaj.vm2.lib.IoLib
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File as JFile
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * Sandboxed `io` library for LuaKT enforcing TDD-031 capabilities and C-3 race safety:
 * - Requires at least one of `files.io`, `files.io.extra`, `files.io.othermods`,
 *   or `files.io.pleaseNitrousIWantSymlinksINeedThemPlease`.
 * - NEVER performs check-then-open: opens the handle first, then validates canonical resolved path
 *   prefixes and symlink absence via `Files.readAttributes(..., NOFOLLOW_LINKS)`.
 * - If post-open validation fails, closes (and deletes if newly created) and throws [LuaError].
 * - `files.io.pleaseNitrousIWantSymlinksINeedThemPlease` disables confinement and symlink rejection.
 */
class TessellateIoLib(
    private val modId: String,
    private val baseFilesDir: JFile,
    private val internalFilesDir: JFile,
    private val modsDir: JFile,
    private val hasCapability: (String) -> Boolean
) : IoLib() {

    private val modSandboxDir: JFile = JFile(modsDir, modId)

    override fun wrapStdin(): File {
        throw LuaError("Permission Denied: io.stdin is disabled in sandbox.")
    }

    override fun wrapStdout(): File {
        return DummyStdFile()
    }

    override fun wrapStderr(): File {
        return DummyStdFile()
    }

    override fun tmpFile(): File {
        throw LuaError("Permission Denied: io.tmpfile is disabled in sandbox.")
    }

    override fun openProgram(prog: String?, mode: String?): File {
        throw LuaError("Permission Denied: io.popen is disabled in sandbox.")
    }

    override fun openFile(
        filename: String,
        readMode: Boolean,
        appendMode: Boolean,
        updateMode: Boolean,
        binaryMode: Boolean
    ): File {
        val hasFilesIo = hasCapability(ModCapabilities.FILES_IO)
        val hasOtherMods = hasCapability(ModCapabilities.FILES_IO_OTHERMODS)
        val hasExtra = hasCapability(ModCapabilities.FILES_IO_EXTRA)
        val hasSymlinks = hasCapability(ModCapabilities.FILES_IO_SYMLINKS)

        if (!hasFilesIo && !hasOtherMods && !hasExtra && !hasSymlinks) {
            throw LuaError("Permission Denied: ${ModCapabilities.FILES_IO} required.")
        }

        val rawCandidate = JFile(filename)
        val targetFile = if (rawCandidate.isAbsolute) {
            rawCandidate
        } else {
            if (!readMode || appendMode || updateMode) {
                if (!modSandboxDir.exists() && !hasSymlinkSegment(modsDir, modSandboxDir)) {
                    modSandboxDir.mkdirs()
                }
            }
            JFile(modSandboxDir, filename)
        }

        val existedBefore = targetFile.exists()
        val rafMode = if (readMode && !appendMode && !updateMode) "r" else "rw"
        val raf = try {
            RandomAccessFile(targetFile, rafMode)
        } catch (ioe: IOException) {
            throw ioe
        }

        try {
            if (!hasSymlinks) {
                validateOpenedPathPostOpen(
                    targetFile = targetFile,
                    hasFilesIo = hasFilesIo,
                    hasOtherMods = hasOtherMods,
                    hasExtra = hasExtra
                )
            }

            if (appendMode) {
                raf.seek(raf.length())
            } else if (!readMode && !updateMode) {
                // Truncate write-mode files ONLY after post-open validation succeeds
                raf.setLength(0L)
            }
            return SandboxedRandomAccessFile(raf)
        } catch (t: Throwable) {
            try {
                raf.close()
            } catch (_: Throwable) {
            }
            if (!existedBefore && rafMode == "rw") {
                try {
                    targetFile.delete()
                } catch (_: Throwable) {
                }
            }
            throw t
        }
    }

    private fun validateOpenedPathPostOpen(
        targetFile: JFile,
        hasFilesIo: Boolean,
        hasOtherMods: Boolean,
        hasExtra: Boolean
    ) {
        val canonicalTarget = targetFile.canonicalFile.path
        val modSandboxCanonical = modSandboxDir.canonicalFile.path
        val modsDirCanonical = modsDir.canonicalFile.path
        val baseFilesCanonical = baseFilesDir.canonicalFile.path
        val internalFilesCanonical = internalFilesDir.canonicalFile.path

        val inModSandbox = isInsideDirectory(canonicalTarget, modSandboxCanonical)
        val inModsDir = isInsideDirectory(canonicalTarget, modsDirCanonical)
        val inAppFiles = isInsideDirectory(canonicalTarget, baseFilesCanonical) ||
            isInsideDirectory(canonicalTarget, internalFilesCanonical)

        // Check symlinks via NOFOLLOW_LINKS on target and along unresolved path inside app roots
        val stopRoots = setOf(
            modSandboxDir.toPath().toAbsolutePath().normalize(),
            modsDir.toPath().toAbsolutePath().normalize(),
            baseFilesDir.toPath().toAbsolutePath().normalize(),
            internalFilesDir.toPath().toAbsolutePath().normalize(),
            modSandboxDir.canonicalFile.toPath(),
            modsDir.canonicalFile.toPath(),
            baseFilesDir.canonicalFile.toPath(),
            internalFilesDir.canonicalFile.toPath()
        )
        if (containsSymbolicLink(targetFile.toPath().toAbsolutePath().normalize(), stopRoots)) {
            throw LuaError(
                "Permission Denied: Symlink traversal blocked (${ModCapabilities.FILES_IO_SYMLINKS} required)."
            )
        }

        when {
            inModSandbox -> {
                if (!hasFilesIo && !hasOtherMods && !hasExtra) {
                    throw LuaError("Permission Denied: ${ModCapabilities.FILES_IO} required.")
                }
            }
            inModsDir -> {
                if (!hasOtherMods && !hasExtra) {
                    throw LuaError("Permission Denied: ${ModCapabilities.FILES_IO_OTHERMODS} required.")
                }
            }
            inAppFiles -> {
                if (!hasExtra) {
                    throw LuaError("Permission Denied: ${ModCapabilities.FILES_IO_EXTRA} required.")
                }
            }
            else -> {
                throw LuaError("Permission Denied: ${ModCapabilities.FILES_IO_EXTRA} required.")
            }
        }
    }

    private fun isInsideDirectory(canonicalFilePath: String, canonicalDirPath: String): Boolean {
        return canonicalFilePath == canonicalDirPath ||
            canonicalFilePath.startsWith(canonicalDirPath + JFile.separator)
    }

    private fun hasSymlinkSegment(root: JFile, child: JFile): Boolean {
        return try {
            val stop = setOf(root.toPath().toAbsolutePath().normalize())
            containsSymbolicLink(child.toPath().toAbsolutePath().normalize(), stop)
        } catch (_: Throwable) {
            false
        }
    }

    private fun containsSymbolicLink(targetPath: Path, stopRoots: Set<Path>): Boolean {
        var cur: Path? = targetPath
        while (cur != null) {
            try {
                if (Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
                    val attrs = Files.readAttributes(
                        cur,
                        BasicFileAttributes::class.java,
                        LinkOption.NOFOLLOW_LINKS
                    )
                    if (attrs.isSymbolicLink) {
                        return true
                    }
                }
            } catch (_: Throwable) {
                // If attributes cannot be read safely with NOFOLLOW_LINKS, deny conservatively
                return true
            }
            if (stopRoots.contains(cur)) break
            cur = cur.parent
        }
        return false
    }

    private inner class DummyStdFile : File() {
        private var closed = false
        private val buffer = ByteArrayOutputStream()

        override fun write(string: LuaString) {
            buffer.write(string.m_bytes, string.m_offset, string.m_length)
        }

        override fun flush() {
            buffer.reset()
        }

        override fun isstdfile(): Boolean = true
        override fun close() { closed = true }
        override fun isclosed(): Boolean = closed
        override fun seek(option: String?, bytecount: Int): Int = 0
        override fun setvbuf(mode: String?, size: Int) = Unit
        override fun remaining(): Int = 0
        override fun peek(): Int = -1
        override fun read(): Int = -1
        override fun read(bytes: ByteArray?, offset: Int, length: Int): Int = -1
    }

    private inner class SandboxedRandomAccessFile(
        private val raf: RandomAccessFile
    ) : File() {
        private var closed = false

        override fun write(string: LuaString) {
            raf.write(string.m_bytes, string.m_offset, string.m_length)
        }

        override fun flush() {
            // RandomAccessFile writes straight through
        }

        override fun isstdfile(): Boolean = false

        override fun close() {
            if (!closed) {
                closed = true
                raf.close()
            }
        }

        override fun isclosed(): Boolean = closed

        override fun seek(option: String?, bytecount: Int): Int {
            when (option) {
                "set" -> raf.seek(bytecount.toLong().coerceAtLeast(0L))
                "end" -> raf.seek((raf.length() + bytecount).coerceAtLeast(0L))
                else -> raf.seek((raf.filePointer + bytecount).coerceAtLeast(0L))
            }
            return raf.filePointer.toInt()
        }

        override fun setvbuf(mode: String?, size: Int) = Unit

        override fun remaining(): Int {
            return (raf.length() - raf.filePointer).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        }

        override fun peek(): Int {
            val pos = raf.filePointer
            val b = raf.read()
            raf.seek(pos)
            if (b < 0) throw EOFException()
            return b
        }

        override fun read(): Int {
            return raf.read()
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            return raf.read(bytes, offset, length)
        }
    }
}
