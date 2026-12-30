package com.nitrous.tessellate.save

import java.io.File

/**
 * Exception raised when attempting to open a pre-`.trf` single-file-per-chunk save directory.
 * Refuses to load without mutating or deleting any files on disk.
 */
class TrfMigrationRequiredException(
    val dialogTitle: String = TrfMigrationDetector.DIALOG_TITLE,
    val dialogMessage: String = TrfMigrationDetector.DIALOG_MESSAGE
) : RuntimeException("$dialogTitle: $dialogMessage")

/**
 * Read-only detector for legacy single-file-per-chunk saves (`c_*.bin`, `c_*.data`,
 * or legacy master chunk files under `chunks/masters/`) that predate the `.trf` region file format.
 */
object TrfMigrationDetector {

    const val DIALOG_TITLE: String = "Trf migration"
    const val DIALOG_MESSAGE: String =
        "lmao bro why are you playing basically unplayable game rn, go make a new world or get me to somehow migrate it"

    const val CHUNKS_DIR_NAME: String = "chunks"
    const val MASTERS_DIR_NAME: String = "masters"

    private fun isIgnoredAuxFile(name: String): Boolean {
        return name.endsWith(".tmp") ||
            name.endsWith(".migtmp") ||
            name.endsWith(".migorig") ||
            name.endsWith(".corrupt") ||
            name.endsWith(".bak") ||
            name.startsWith(".")
    }

    /**
     * Returns `true` if [worldDir] contains legacy single-file chunk/sidecar/master files.
     * Strictly read-only: never creates, renames, or deletes anything.
     */
    fun isPreTrfSaveDirectory(worldDir: File): Boolean {
        if (!worldDir.exists() || !worldDir.isDirectory) return false
        val chunksDir = File(worldDir, CHUNKS_DIR_NAME)
        if (!chunksDir.exists() || !chunksDir.isDirectory) return false

        val chunkEntries = chunksDir.listFiles()
        if (chunkEntries != null) {
            for (entry in chunkEntries) {
                if (!entry.isFile) continue
                val name = entry.name
                if (isIgnoredAuxFile(name)) continue
                if (name.startsWith(ChunkFilenameCodec.PREFIX) &&
                    (name.endsWith(ChunkFilenameCodec.EXT_BIN) || name.endsWith(ChunkFilenameCodec.EXT_DATA))
                ) {
                    return true
                }
            }
        }

        val mastersDir = File(chunksDir, MASTERS_DIR_NAME)
        if (mastersDir.exists() && mastersDir.isDirectory) {
            val masterEntries = mastersDir.listFiles()
            if (masterEntries != null) {
                for (entry in masterEntries) {
                    if (!entry.isFile) continue
                    val name = entry.name
                    if (isIgnoredAuxFile(name)) continue
                    if (name.endsWith(ChunkFilenameCodec.EXT_BIN)) {
                        return true
                    }
                }
            }
        }

        return false
    }
}
