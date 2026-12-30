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
    private val hasCapability: (String) -> Boolean,
    private val authorizer: ModFilesystemAuthorizer = ModFilesystemAuthorizer(baseFilesDir, internalFilesDir, modsDir)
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
        val isReadOnly = readMode && !appendMode && !updateMode
        val prelimOp = if (isReadOnly) ModFsOperation.READ else ModFsOperation.WRITE

        // 1. Pre-open authorization: normalizes alternate paths, resolves symlinks, blocks protected files
        //    BEFORE RandomAccessFile("rw") can create or touch protected files or symlink targets on disk.
        val preAuth = authorizer.authorize(
            modId = modId,
            operation = prelimOp,
            rawPath = filename,
            hasCapability = hasCapability
        )
        if (!preAuth.allowed) {
            throw LuaError(preAuth.denialReason ?: "Permission Denied: File access blocked.")
        }

        val targetFile = preAuth.normalizedPath.toFile()
        if (!isReadOnly) {
            val parent = targetFile.parentFile
            if (parent != null && !parent.exists()) {
                val hasSymlinks = hasCapability(ModCapabilities.FILES_IO_SYMLINKS)
                if (hasSymlinks || !hasSymlinkSegment(modsDir, parent)) {
                    parent.mkdirs()
                }
            }
        }

        val existedBefore = targetFile.exists()
        val effectiveOp = if (!isReadOnly && !existedBefore) ModFsOperation.CREATE else prelimOp
        if (effectiveOp != prelimOp) {
            val createAuth = authorizer.authorize(
                modId = modId,
                operation = ModFsOperation.CREATE,
                rawPath = filename,
                hasCapability = hasCapability
            )
            if (!createAuth.allowed) {
                throw LuaError(createAuth.denialReason ?: "Permission Denied: File creation blocked.")
            }
        }

        val rafMode = if (isReadOnly) "r" else "rw"
        val raf = try {
            RandomAccessFile(targetFile, rafMode)
        } catch (ioe: IOException) {
            throw ioe
        }

        try {
            // 2. Post-open verification (C-3 TOCTOU protection & live revocation guard)
            val postAuth = authorizer.authorize(
                modId = modId,
                operation = effectiveOp,
                rawPath = filename,
                hasCapability = hasCapability
            )
            if (!postAuth.allowed) {
                throw LuaError(postAuth.denialReason ?: "Permission Denied: File access blocked.")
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

    private fun hasSymlinkSegment(root: JFile, child: JFile): Boolean {
        return try {
            val stop = setOf(root.toPath().toAbsolutePath().normalize())
            authorizer.containsSymbolicLink(child.toPath().toAbsolutePath().normalize(), stop)
        } catch (_: Throwable) {
            false
        }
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
