package com.dawnyew.app.capture

import android.graphics.Bitmap
import com.dawnyew.platform.ocr.CaptureTiming
import kotlin.math.max

/** Both screen APIs first capture the native display, then feed OCR the same filtered resolution. */
internal object CaptureScreenPixels {
    /** Takes ownership of source. */
    fun forRecognition(source: Bitmap): Bitmap {
        val scale = 1920.0 / max(source.width, source.height)
        if (scale >= 1.0) return source
        try {
            CaptureTiming.mark("DY.scaleBegin")
            val scaled = Bitmap.createScaledBitmap(source, (source.width * scale).toInt().coerceAtLeast(1),
                (source.height * scale).toInt().coerceAtLeast(1), true)
            if (scaled !== source) source.recycle()
            CaptureTiming.mark("DY.scaleEnd")
            return scaled
        } catch (failure: Throwable) {
            source.recycle()
            throw failure
        }
    }
}
