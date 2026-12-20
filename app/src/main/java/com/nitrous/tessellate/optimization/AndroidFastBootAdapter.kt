package com.nitrous.tessellate.optimization

import android.content.Context
import java.io.File

/**
 * Android ART adapter for TDD-034b Section 1.3 FastBoot class prefetching.
 *
 * Strictly invokes `Class.forName(name, false, loader)` so static initializers (`<clinit>`)
 * never execute prematurely on the background prefetch worker.
 */
class AndroidFastBootAdapter : FastBootAdapter {
    override fun loadClassWithoutInit(className: String, classLoader: ClassLoader): Boolean {
        return try {
            Class.forName(className, false, classLoader)
            true
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        const val CATALOG_FILE_NAME = "fastboot_catalog.txt"

        fun createCatalogStore(context: Context): FastBootCatalogStore {
            return FastBootCatalogStore(File(context.filesDir, CATALOG_FILE_NAME))
        }

        fun createPrefetcher(context: Context, enabled: Boolean = false): FastBootPrefetcher {
            return FastBootPrefetcher(
                adapter = AndroidFastBootAdapter(),
                catalogStore = createCatalogStore(context),
                enabled = enabled
            )
        }
    }
}
