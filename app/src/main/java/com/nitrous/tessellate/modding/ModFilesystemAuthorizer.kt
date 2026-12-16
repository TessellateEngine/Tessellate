package com.nitrous.tessellate.modding

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

enum class ModFsOperation {
    READ,
    WRITE,
    CREATE,
    DELETE,
    REPLACE,
    RENAME
}

data class ModFsAuthorizationResult(
    val allowed: Boolean,
    val normalizedPath: Path,
    val resolvedRealPath: Path,
    val denialReason: String? = null
)

/**
 * Centralized filesystem authorization & protected-file denylist enforcement for Tessellate mods (TDD-032.5 Section 4 & 5).
 *
 * - Normalizes alternate path forms (backslashes, `.` / `..`, trailing separators).
 * - Resolves symbolic links & canonical paths before validating access.
 * - Blocks protected files (`Permissions.json`, `manifest.yml`, `granted.json`, `consent.json`, `mod_consents.json`)
 *   against ordinary `files.io`, `files.io.extra`, `files.io.othermods`, and symlink-escalation permissions.
 * - Permits protected-file access ONLY when the active mod holds [ModCapabilities.ULTRA_PROTECTED_FILES]
 *   IN ADDITION TO the appropriate `files.io*` directory scope capability.
 */
class ModFilesystemAuthorizer(
    private val baseFilesDir: File,
    private val internalFilesDir: File,
    private val modsDir: File
) {
    fun authorize(
        modId: String,
        operation: ModFsOperation,
        rawPath: String,
        hasCapability: (String) -> Boolean,
        destinationRawPath: String? = null
    ): ModFsAuthorizationResult {
        val hasFilesIo = hasCapability(ModCapabilities.FILES_IO)
        val hasOtherMods = hasCapability(ModCapabilities.FILES_IO_OTHERMODS)
        val hasExtra = hasCapability(ModCapabilities.FILES_IO_EXTRA)
        val hasSymlinks = hasCapability(ModCapabilities.FILES_IO_SYMLINKS)
        val hasUltra = hasCapability(ModCapabilities.ULTRA_PROTECTED_FILES)

        val modSandboxDir = File(modsDir, modId)

        val sourceCheck = checkSinglePath(
            modSandboxDir = modSandboxDir,
            operation = operation,
            rawPath = rawPath,
            hasFilesIo = hasFilesIo,
            hasOtherMods = hasOtherMods,
            hasExtra = hasExtra,
            hasSymlinks = hasSymlinks,
            hasUltra = hasUltra
        )
        if (!sourceCheck.allowed) return sourceCheck

        if (destinationRawPath != null) {
            val destOp = if (operation == ModFsOperation.RENAME) ModFsOperation.RENAME else ModFsOperation.REPLACE
            val destCheck = checkSinglePath(
                modSandboxDir = modSandboxDir,
                operation = destOp,
                rawPath = destinationRawPath,
                hasFilesIo = hasFilesIo,
                hasOtherMods = hasOtherMods,
                hasExtra = hasExtra,
                hasSymlinks = hasSymlinks,
                hasUltra = hasUltra
            )
            if (!destCheck.allowed) return destCheck
        }

        return sourceCheck
    }

    private fun checkSinglePath(
        modSandboxDir: File,
        operation: ModFsOperation,
        rawPath: String,
        hasFilesIo: Boolean,
        hasOtherMods: Boolean,
        hasExtra: Boolean,
        hasSymlinks: Boolean,
        hasUltra: Boolean
    ): ModFsAuthorizationResult {
        val sanitizedRaw = normalizeRawPathInput(rawPath)
        val candidateFile = File(sanitizedRaw).let { f ->
            if (f.isAbsolute) f else File(modSandboxDir, sanitizedRaw)
        }
        val normalizedPath = candidateFile.toPath().toAbsolutePath().normalize()
        val resolvedRealPath = resolveRealPathFollowingSymlinks(normalizedPath)

        // 1. Directory/file capability check: ULTRA alone never grants arbitrary filesystem access.
        if (!hasFilesIo && !hasOtherMods && !hasExtra && !hasSymlinks) {
            return ModFsAuthorizationResult(
                allowed = false,
                normalizedPath = normalizedPath,
                resolvedRealPath = resolvedRealPath,
                denialReason = "Permission Denied: ${ModCapabilities.FILES_IO} required."
            )
        }

        // 2. Protected-file denylist (applies across ALL operations, alternate paths, and symlinks)
        //    Cannot be bypassed by files.io, files.io.extra, files.io.othermods, or files.io.symlinks.
        val normalizedFileName = normalizedPath.fileName?.toString().orEmpty()
        val resolvedFileName = resolvedRealPath.fileName?.toString().orEmpty()
        val targetsProtectedFile = isProtectedFileName(normalizedFileName) || isProtectedFileName(resolvedFileName)

        if (targetsProtectedFile && !hasUltra) {
            return ModFsAuthorizationResult(
                allowed = false,
                normalizedPath = normalizedPath,
                resolvedRealPath = resolvedRealPath,
                denialReason = "Permission Denied: Protected file '${resolvedFileName.ifEmpty { normalizedFileName }}' cannot be accessed during $operation without Ultra-tier permission."
            )
        }

        // 3. Symlink traversal check unless FILES_IO_SYMLINKS is granted
        if (!hasSymlinks) {
            val stopRoots = setOf(
                modSandboxDir.toPath().toAbsolutePath().normalize(),
                modsDir.toPath().toAbsolutePath().normalize(),
                baseFilesDir.toPath().toAbsolutePath().normalize(),
                internalFilesDir.toPath().toAbsolutePath().normalize(),
                resolveRealPathFollowingSymlinks(modSandboxDir.toPath().toAbsolutePath().normalize()),
                resolveRealPathFollowingSymlinks(modsDir.toPath().toAbsolutePath().normalize()),
                resolveRealPathFollowingSymlinks(baseFilesDir.toPath().toAbsolutePath().normalize()),
                resolveRealPathFollowingSymlinks(internalFilesDir.toPath().toAbsolutePath().normalize())
            )
            if (containsSymbolicLink(normalizedPath, stopRoots)) {
                return ModFsAuthorizationResult(
                    allowed = false,
                    normalizedPath = normalizedPath,
                    resolvedRealPath = resolvedRealPath,
                    denialReason = "Permission Denied: Symlink traversal blocked (${ModCapabilities.FILES_IO_SYMLINKS} required)."
                )
            }

            // 4. Scope prefix check against canonical/real resolved path
            val modSandboxReal = resolveRealPathFollowingSymlinks(modSandboxDir.toPath().toAbsolutePath().normalize())
            val modsDirReal = resolveRealPathFollowingSymlinks(modsDir.toPath().toAbsolutePath().normalize())
            val baseFilesReal = resolveRealPathFollowingSymlinks(baseFilesDir.toPath().toAbsolutePath().normalize())
            val internalFilesReal = resolveRealPathFollowingSymlinks(internalFilesDir.toPath().toAbsolutePath().normalize())

            val inModSandbox = isInsideDirectory(resolvedRealPath, modSandboxReal)
            val inModsDir = isInsideDirectory(resolvedRealPath, modsDirReal)
            val inAppFiles = isInsideDirectory(resolvedRealPath, baseFilesReal) ||
                isInsideDirectory(resolvedRealPath, internalFilesReal)

            val scopeDenial = when {
                inModSandbox -> if (!hasFilesIo && !hasOtherMods && !hasExtra) {
                    "Permission Denied: ${ModCapabilities.FILES_IO} required."
                } else null
                inModsDir -> if (!hasOtherMods && !hasExtra) {
                    "Permission Denied: ${ModCapabilities.FILES_IO_OTHERMODS} required."
                } else null
                inAppFiles -> if (!hasExtra) {
                    "Permission Denied: ${ModCapabilities.FILES_IO_EXTRA} required."
                } else null
                else -> "Permission Denied: ${ModCapabilities.FILES_IO_EXTRA} required."
            }
            if (scopeDenial != null) {
                return ModFsAuthorizationResult(
                    allowed = false,
                    normalizedPath = normalizedPath,
                    resolvedRealPath = resolvedRealPath,
                    denialReason = scopeDenial
                )
            }
        }

        return ModFsAuthorizationResult(
            allowed = true,
            normalizedPath = normalizedPath,
            resolvedRealPath = resolvedRealPath
        )
    }

    fun containsSymbolicLink(targetPath: Path, stopRoots: Set<Path>): Boolean {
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
                // Deny conservatively if attributes cannot be read safely
                return true
            }
            if (stopRoots.contains(cur)) break
            cur = cur.parent
        }
        return false
    }

    private fun resolveRealPathFollowingSymlinks(normalizedPath: Path): Path {
        return try {
            if (Files.exists(normalizedPath)) {
                return normalizedPath.toRealPath()
            }
            var current = normalizedPath
            var hops = 0
            while (hops < 16) {
                hops++
                if (Files.exists(current)) {
                    return current.toRealPath()
                }
                if (Files.isSymbolicLink(current)) {
                    val rawTarget = Files.readSymbolicLink(current)
                    val resolvedTarget = (current.parent ?: current).resolve(rawTarget).toAbsolutePath().normalize()
                    current = resolvedTarget
                    continue
                }
                // Walk up until an existing or symlinked ancestor is reached, then re-append tail
                val tail = ArrayDeque<Path>()
                var anc: Path? = current
                while (anc != null && !Files.exists(anc, LinkOption.NOFOLLOW_LINKS)) {
                    anc.fileName?.let { tail.addFirst(it) }
                    anc = anc.parent
                }
                if (anc != null && Files.isSymbolicLink(anc)) {
                    val rawTarget = Files.readSymbolicLink(anc)
                    var rebuilt = (anc.parent ?: anc).resolve(rawTarget).toAbsolutePath().normalize()
                    for (segment in tail) {
                        rebuilt = rebuilt.resolve(segment).normalize()
                    }
                    current = rebuilt
                    continue
                }
                var resolved = if (anc != null) {
                    try {
                        anc.toRealPath()
                    } catch (_: Throwable) {
                        anc.toAbsolutePath().normalize()
                    }
                } else {
                    current
                }
                for (segment in tail) {
                    resolved = resolved.resolve(segment).normalize()
                }
                return resolved
            }
            current
        } catch (_: Throwable) {
            try {
                normalizedPath.toFile().canonicalFile.toPath()
            } catch (_: Throwable) {
                normalizedPath
            }
        }
    }

    private fun normalizeRawPathInput(rawPath: String): String {
        val replacedSlashes = rawPath.trim().replace('\\', '/')
        return if (replacedSlashes.length > 1) {
            replacedSlashes.trimEnd('/')
        } else {
            replacedSlashes
        }
    }

    private fun isInsideDirectory(candidate: Path, root: Path): Boolean {
        return candidate == root || candidate.startsWith(root)
    }

    companion object {
        val PROTECTED_FILENAMES_LOWER = setOf(
            "permissions.json",
            "manifest.yml",
            "granted.json",
            "consent.json",
            ModConsentStore.CONSENTS_FILE_NAME.lowercase()
        )

        fun isProtectedFileName(fileName: String?): Boolean {
            if (fileName.isNullOrBlank()) return false
            val trimmed = fileName.trim().trimEnd('/', '\\').lowercase()
            return PROTECTED_FILENAMES_LOWER.contains(trimmed)
        }
    }
}
