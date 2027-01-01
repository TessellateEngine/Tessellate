package com.nitrous.tessellate.desktop.benchmark

import com.nitrous.tessellate.optimization.GcCountProvider
import java.lang.management.ManagementFactory

/**
 * Desktop JVM implementation of [GcCountProvider] backed by `java.lang.management`.
 * Lives exclusively in `:desktop` (never packaged into `:core` or `:app`).
 */
object JvmGcCountProvider : GcCountProvider {
    override fun readGcCount(): Long = try {
        val beans = ManagementFactory.getGarbageCollectorMXBeans()
        if (beans.isEmpty()) {
            -1L
        } else {
            var sum = 0L
            for (i in 0 until beans.size) {
                val c = beans[i].collectionCount
                if (c > 0L) sum += c
            }
            sum
        }
    } catch (_: Throwable) {
        -1L
    }
}
