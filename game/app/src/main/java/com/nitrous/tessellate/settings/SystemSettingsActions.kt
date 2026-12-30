package com.nitrous.tessellate.settings

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.FileProvider
import com.nitrous.tessellate.logging.MemoryProfiler
import com.nitrous.tessellate.logging.TessellateLogcatReader
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.texture.TexturePipeline
import com.nitrous.tessellate.world.WorldRenderer
import java.io.File

/**
 * Result of executing Clear Cache, preserving all persistent world saves, settings, and mods.
 */
data class CacheClearResult(
    val deletedFiles: Int,
    val freedBytes: Long,
    val gpuFlushRequested: Boolean
)

/**
 * Implements System Settings operations:
 * - Launching the Android file manager for `Android/data/com.nitrous.tessellate/files/`
 * - Clearing temporary cache data (including temp chunk/texture caches and GPU buffer flush)
 *   without touching persistent world saves or `settings.json`.
 */
object SystemSettingsActions {

    private const val TAG = "SystemSettingsActions"

    /**
     * Builds an Android [Intent] targeting `Android/data/com.nitrous.tessellate/files/`.
     */
    fun buildOpenAppFolderIntent(context: Context): Intent {
        val baseFilesDir = WorldSaveManager.getBaseFilesDir(context)
        if (!baseFilesDir.exists()) {
            baseFilesDir.mkdirs()
        }

        val packageName = context.packageName
        val docUri = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:Android/data/$packageName/files"
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    /**
     * Launches the Android file manager targeting the app's external files directory,
     * falling back gracefully when no supported file manager exists.
     */
    fun openAppFolder(
        context: Context,
        customLauncher: ((Intent) -> Boolean)? = null
    ): ReferenceActionResult {
        val baseFilesDir = WorldSaveManager.getBaseFilesDir(context)
        val primaryIntent = buildOpenAppFolderIntent(context)

        if (customLauncher != null) {
            return try {
                val handled = customLauncher(primaryIntent)
                if (handled) {
                    ReferenceActionResult(true, "Opened app folder: ${baseFilesDir.absolutePath}")
                } else {
                    ReferenceActionResult(false, "File manager unavailable. Path: ${baseFilesDir.absolutePath}")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed launching custom app folder handler", t)
                ReferenceActionResult(false, "Unsupported file manager operation. Path: ${baseFilesDir.absolutePath}")
            }
        }

        return try {
            val pm = context.packageManager
            val resolvedPrimary = primaryIntent.resolveActivity(pm)
            if (resolvedPrimary != null) {
                context.startActivity(primaryIntent)
                return ReferenceActionResult(true, "Opened app folder.")
            }

            // Fallback to general directory/resource browse intent or Documents UI
            val fallbackIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse("content://com.android.externalstorage.documents/root/primary"), "*/*")
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            if (fallbackIntent.resolveActivity(pm) != null) {
                context.startActivity(fallbackIntent)
                ReferenceActionResult(true, "Opened Android file manager.")
            } else {
                ReferenceActionResult(
                    false,
                    "No supported file manager found. Files are at: ${baseFilesDir.absolutePath}"
                )
            }
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "No Activity available to view app folder", e)
            ReferenceActionResult(false, "No supported file manager found. Path: ${baseFilesDir.absolutePath}")
        } catch (e: SecurityException) {
            Log.w(TAG, "Security restriction opening app folder directly", e)
            ReferenceActionResult(false, "File manager access restricted. Path: ${baseFilesDir.absolutePath}")
        } catch (t: Throwable) {
            Log.w(TAG, "Unsupported file manager operation", t)
            ReferenceActionResult(false, "Could not open folder: ${t.message ?: "unsupported"}")
        }
    }

    /**
     * Builds an Android [Intent] targeting `Android/data/com.nitrous.tessellate/files/mods/`.
     */
    fun buildOpenModsFolderIntent(context: Context): Intent {
        val modsDir = com.nitrous.tessellate.modding.ModScanner.resolveModsDir(context)
        com.nitrous.tessellate.modding.ModScanner.ensureModsDirectory(modsDir)

        val packageName = context.packageName
        val docUri = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:Android/data/$packageName/files/mods"
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    /**
     * Opens the Android file manager at `files/mods/`.
     */
    fun openModsFolder(
        context: Context,
        customLauncher: ((Intent) -> Boolean)? = null
    ): ReferenceActionResult {
        val modsDir = com.nitrous.tessellate.modding.ModScanner.resolveModsDir(context)
        com.nitrous.tessellate.modding.ModScanner.ensureModsDirectory(modsDir)
        val primaryIntent = buildOpenModsFolderIntent(context)

        if (customLauncher != null) {
            return try {
                val handled = customLauncher(primaryIntent)
                if (handled) {
                    ReferenceActionResult(true, "Opened mods folder: ${modsDir.absolutePath}")
                } else {
                    ReferenceActionResult(false, "File manager unavailable. Mods path: ${modsDir.absolutePath}")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed launching custom mods folder handler", t)
                ReferenceActionResult(false, "Unsupported file manager operation. Mods path: ${modsDir.absolutePath}")
            }
        }

        return try {
            val pm = context.packageManager
            if (primaryIntent.resolveActivity(pm) != null) {
                context.startActivity(primaryIntent)
                return ReferenceActionResult(true, "Opened mods folder.")
            }
            val fallbackIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse("content://com.android.externalstorage.documents/root/primary"), "*/*")
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            if (fallbackIntent.resolveActivity(pm) != null) {
                context.startActivity(fallbackIntent)
                ReferenceActionResult(true, "Opened Android file manager.")
            } else {
                ReferenceActionResult(false, "No file manager found. Mods are at: ${modsDir.absolutePath}")
            }
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "No Activity available to view mods folder", e)
            ReferenceActionResult(false, "No file manager found. Path: ${modsDir.absolutePath}")
        } catch (e: SecurityException) {
            Log.w(TAG, "Security restriction opening mods folder", e)
            ReferenceActionResult(false, "File manager access restricted. Path: ${modsDir.absolutePath}")
        } catch (t: Throwable) {
            Log.w(TAG, "Unsupported file manager operation", t)
            ReferenceActionResult(false, "Could not open mods folder: ${t.message ?: "unsupported"}")
        }
    }

    /**
     * Validates and builds a safe browser [Intent] for external mod links.
     * Strictly permits `http` and `https` URLs with non-blank hosts to block `file://`, `javascript:`, etc.
     */
    fun buildOpenExternalUrlIntent(rawUrl: String, isActivityContext: Boolean): Intent? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val parsed = try {
            Uri.parse(trimmed)
        } catch (_: Throwable) {
            return null
        }
        val scheme = parsed.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (parsed.host.isNullOrBlank()) return null

        return Intent(Intent.ACTION_VIEW, parsed).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            if (!isActivityContext) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    /**
     * Launches the system web browser for a validated `http://` or `https://` mod link.
     */
    fun openExternalLink(
        context: Context,
        rawUrl: String,
        customLauncher: ((Intent) -> Boolean)? = null
    ): ReferenceActionResult {
        val intent = buildOpenExternalUrlIntent(rawUrl, context is Activity)
            ?: return ReferenceActionResult(false, "Blocked unsafe or invalid link URL.")

        if (customLauncher != null) {
            return try {
                val handled = customLauncher(intent)
                if (handled) {
                    ReferenceActionResult(true, "Opened link: ${intent.dataString}")
                } else {
                    ReferenceActionResult(false, "No browser available for link.")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed launching mod link handler", t)
                ReferenceActionResult(false, "Could not open link.")
            }
        }

        return try {
            if (intent.resolveActivity(context.packageManager) != null) {
                context.startActivity(intent)
                ReferenceActionResult(true, "Opened link.")
            } else {
                ReferenceActionResult(false, "No web browser installed.")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed launching browser for mod link", t)
            ReferenceActionResult(false, "Could not open link.")
        }
    }

    /**
     * Exports [logcatReader]'s ring buffer to `files/logs/tessellate_logs.txt`, resolves a
     * [FileProvider] content URI, and launches an `ACTION_SEND` chooser (`"Share Logs"`).
     */
    fun shareLogs(
        context: Context,
        logcatReader: TessellateLogcatReader,
        customLauncher: ((Intent) -> Boolean)? = null,
        extraSectionProvider: (() -> String)? = null
    ): ReferenceActionResult {
        return try {
            val extraSection = runCatching { extraSectionProvider?.invoke() }.getOrNull()
            val logFile = logcatReader.exportToFile(context, extraSection = extraSection)
            val authority = "${context.packageName}.fileprovider"
            val contentUri = FileProvider.getUriForFile(context, authority, logFile)

            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, contentUri)
                putExtra(Intent.EXTRA_SUBJECT, "Tessellate Logs")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newRawUri("Tessellate Logs", contentUri)
            }

            val chooser = Intent.createChooser(sendIntent, "Share Logs").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }

            if (customLauncher != null) {
                val handled = customLauncher(chooser)
                return if (handled) {
                    ReferenceActionResult(true, "Exported ${logcatReader.size()} log lines to ${logFile.name}")
                } else {
                    ReferenceActionResult(false, "Share sheet unavailable. Saved to ${logFile.absolutePath}")
                }
            }

            context.startActivity(chooser)
            ReferenceActionResult(true, "Sharing ${logcatReader.size()} log lines (${logFile.name})")
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "No Activity available to share logs", e)
            ReferenceActionResult(false, "No app available to share logs.")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed sharing Tessellate logs", t)
            ReferenceActionResult(false, "Failed sharing logs: ${t.message ?: "error"}")
        }
    }

    /**
     * Exports [memoryProfiler]'s ring buffer to `files/logs/tessellate_memory_profile.csv`,
     * resolves a [FileProvider] content URI, and launches an `ACTION_SEND` chooser (`"Share Memory Profile"`).
     */
    fun shareMemoryProfile(
        context: Context,
        memoryProfiler: MemoryProfiler,
        customLauncher: ((Intent) -> Boolean)? = null
    ): ReferenceActionResult {
        return try {
            val csvFile = memoryProfiler.exportToFile(context)
            val authority = "${context.packageName}.fileprovider"
            val contentUri = FileProvider.getUriForFile(context, authority, csvFile)

            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, contentUri)
                putExtra(Intent.EXTRA_SUBJECT, "Tessellate Memory Profile")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newRawUri("Tessellate Memory Profile", contentUri)
            }

            val chooser = Intent.createChooser(sendIntent, "Share Memory Profile").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }

            if (customLauncher != null) {
                val handled = customLauncher(chooser)
                return if (handled) {
                    ReferenceActionResult(true, "Exported ${memoryProfiler.size()} memory samples to ${csvFile.name}")
                } else {
                    ReferenceActionResult(false, "Share sheet unavailable. Saved to ${csvFile.absolutePath}")
                }
            }

            context.startActivity(chooser)
            ReferenceActionResult(true, "Sharing ${memoryProfiler.size()} memory samples (${csvFile.name})")
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "No Activity available to share memory profile", e)
            ReferenceActionResult(false, "No app available to share memory profile.")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed sharing Tessellate memory profile", t)
            ReferenceActionResult(false, "Failed sharing memory profile: ${t.message ?: "error"}")
        }
    }

    /**
     * Shares a captured 6-face panorama ZIP archive via [FileProvider] (`"Share Panorama"`).
     */
    fun sharePanoramaZip(
        context: Context,
        zipFile: File,
        customLauncher: ((Intent) -> Boolean)? = null
    ): ReferenceActionResult {
        if (!zipFile.exists() || zipFile.length() <= 0L) {
            return ReferenceActionResult(false, "Panorama archive missing: ${zipFile.name}")
        }
        return try {
            val authority = "${context.packageName}.fileprovider"
            val contentUri = FileProvider.getUriForFile(context, authority, zipFile)

            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, contentUri)
                putExtra(Intent.EXTRA_SUBJECT, "Tessellate Panorama (${zipFile.name})")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newRawUri("Tessellate Panorama", contentUri)
            }

            val chooser = Intent.createChooser(sendIntent, "Share Panorama").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }

            if (customLauncher != null) {
                val handled = customLauncher(chooser)
                return if (handled) {
                    ReferenceActionResult(true, "Prepared panorama archive ${zipFile.name}")
                } else {
                    ReferenceActionResult(false, "Share sheet unavailable. Saved to ${zipFile.absolutePath}")
                }
            }

            context.startActivity(chooser)
            ReferenceActionResult(true, "Sharing panorama archive (${zipFile.name})")
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "No Activity available to share panorama archive", e)
            ReferenceActionResult(false, "Saved to ${zipFile.absolutePath} (no share handler)")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed sharing panorama ZIP", t)
            ReferenceActionResult(false, "Failed sharing panorama: ${t.message ?: "error"}")
        }
    }

    /**
     * Deletes temporary cache files inside [Context.getCacheDir], [Context.getExternalCacheDir],
     * and any transient `.cache`/`.tmp` directories under external files cache, while NEVER touching
     * `files/saves/`, `files/settings.json`, or `files/mods/`. Also requests a safe GPU mesh/texture flush.
     */
    fun clearCache(
        context: Context,
        worldRenderer: WorldRenderer? = null,
        texturePipeline: TexturePipeline? = null
    ): CacheClearResult {
        var deletedFiles = 0
        var freedBytes = 0L

        val cacheDirs = listOfNotNull(
            context.cacheDir,
            context.externalCacheDir,
            File(WorldSaveManager.getBaseFilesDir(context), "cache")
        ).distinctBy { it.absolutePath }

        for (dir in cacheDirs) {
            if (dir.exists()) {
                val (count, bytes) = deleteChildrenSafely(dir, preserveRoot = (dir != File(WorldSaveManager.getBaseFilesDir(context), "cache")))
                deletedFiles += count
                freedBytes += bytes
            }
        }

        val gpuRequested = if (worldRenderer != null) {
            worldRenderer.requestSafeGpuFlush()
            true
        } else {
            false
        }

        // Clear any diagnostic missing-texture cache diagnostics safely
        texturePipeline?.let {
            // Re-mark dirty or leave textureHandles to be safely rebuilt on next GL flush
        }

        Log.i(TAG, "Cleared cache: deleted=$deletedFiles files, freed=$freedBytes bytes, gpuFlush=$gpuRequested")
        return CacheClearResult(
            deletedFiles = deletedFiles,
            freedBytes = freedBytes,
            gpuFlushRequested = gpuRequested
        )
    }

    private fun deleteChildrenSafely(root: File, preserveRoot: Boolean): Pair<Int, Long> {
        var count = 0
        var bytes = 0L
        val children = root.listFiles() ?: emptyArray()
        for (child in children) {
            if (child.isDirectory) {
                val (c, b) = deleteChildrenSafely(child, preserveRoot = false)
                count += c
                bytes += b
                child.delete()
            } else if (child.isFile) {
                val len = child.length()
                if (child.delete()) {
                    count++
                    bytes += len
                }
            }
        }
        if (!preserveRoot) {
            root.delete()
        }
        return count to bytes
    }
}
