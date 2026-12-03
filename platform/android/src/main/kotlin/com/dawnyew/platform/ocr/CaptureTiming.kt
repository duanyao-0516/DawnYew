package com.dawnyew.platform.ocr

import android.os.Trace

/** Optional system-trace markers. Callers use literal phase names only, never screenshot data.
 * Each marker opens and closes on one thread, including when the surrounding coroutine migrates.
 */
object CaptureTiming {
    val enabled: Boolean get() = Trace.isEnabled()

    fun mark(phase: String) {
        if (enabled) {
            Trace.beginSection(phase)
            Trace.endSection()
        }
    }
}
