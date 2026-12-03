package com.dawnyew.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

internal class FloatingCatView(context: Context) : View(context) {
    var onRight = true
        set(value) { if (field != value) { field = value; invalidate() } }

    private val sticker = cachedSticker ?: context.assets.open(ASSET).use { stream ->
        requireNotNull(BitmapFactory.decodeStream(stream)).also { cachedSticker = it }
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bounds = RectF()

    override fun onDraw(canvas: Canvas) {
        bounds.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.save()
        if (!onRight) canvas.scale(-1f, 1f, width / 2f, 0f)
        canvas.drawBitmap(sticker, null, bounds, paint)
        canvas.restore()
    }

    private companion object {
        // Compose packages the settings preview's drawable into the Android asset manager.
        const val ASSET = "composeResources/com.dawnyew.ui.resources/drawable/floating_cat.png"
        var cachedSticker: Bitmap? = null
    }
}
