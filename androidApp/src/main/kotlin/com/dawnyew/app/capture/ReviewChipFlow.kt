package com.dawnyew.app.capture

import android.content.Context
import android.view.View
import android.view.ViewGroup
import kotlin.math.max
import kotlin.math.roundToInt

/** Places whole choices on a line when they fit. Long names can wrap inside a single choice. */
internal class ReviewChipFlow(context: Context) : ViewGroup(context) {
    private val gap = (6 * resources.displayMetrics.density).roundToInt()
    override fun generateDefaultLayoutParams() = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            child.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        }
        setMeasuredDimension(width, resolveSize(rows(width, false), heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) { rows(r - l, true) }

    private fun rows(width: Int, layout: Boolean): Int {
        var first = 0
        var used = 0
        var top = 0
        var height = 0

        fun finishRow(end: Int) {
            if (layout) {
                var x = 0
                for (index in first until end) {
                    val item = getChildAt(index)
                    if (item.visibility == View.GONE) continue
                    val w = item.measuredWidth
                    val h = item.measuredHeight
                    val start = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - x - w else x
                    val y = top + (height - h) / 2
                    item.layout(start, y, start + w, y + h)
                    x += w + gap
                }
            }
            top += height
            used = 0
            height = 0
            first = end
        }

        for (index in 0 until childCount) {
            val item = getChildAt(index)
            if (item.visibility == View.GONE) continue
            if (used > 0 && used + item.measuredWidth > width) finishRow(index)
            used += item.measuredWidth + gap
            height = max(height, item.measuredHeight)
        }
        finishRow(childCount)
        return top
    }
}
