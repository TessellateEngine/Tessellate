package com.nitrous.tessellate.storage

import android.content.Context
import com.nitrous.tessellate.save.WorldSaveManager
import java.io.File

/**
 * Android [WorldStorage] implementation resolving world save directories under `context.filesDir/saves`.
 */
class AndroidWorldStorage(
    context: Context
) : WorldStorage {

    private val savesRootDir: File = File(
        (context.applicationContext ?: context).filesDir,
        WorldSaveManager.SAVES_DIR_NAME
    )

    override fun resolveWorldDirectory(worldId: String): File {
        val safeName = WorldSaveManager.sanitizeFolderName(worldId)
        val candidate = File(savesRootDir, safeName)
        val canonicalRoot = savesRootDir.canonicalPath
        val canonicalCandidate = candidate.canonicalPath
        require(
            canonicalCandidate == canonicalRoot ||
                canonicalCandidate.startsWith(canonicalRoot + File.separator)
        ) {
            "Resolved world directory escapes saves root: $worldId"
        }
        return candidate
    }
}
