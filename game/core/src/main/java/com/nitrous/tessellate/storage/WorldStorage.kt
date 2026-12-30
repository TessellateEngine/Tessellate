package com.nitrous.tessellate.storage

import java.io.File

/**
 * Platform-independent abstraction for resolving a world's root directory from its identifier.
 */
interface WorldStorage {
    fun resolveWorldDirectory(worldId: String): File
}
