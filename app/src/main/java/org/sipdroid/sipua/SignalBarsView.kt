package org.sipdroid.sipua

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Four rounded signal bars (like cellular bars) showing call quality 0..=4.
 *
 * 4 = excellent (green), 3 = good (light green), 2 = fair (amber),
 * 1 = poor (red), 0 = connecting (four dim bars).
 */
class SignalBarsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var level = 0

    fun setLevel(level: Int) {
        val clamped = level.coerceIn(0, 4)
        if (clamped == this.level) return
        this.level = clamped
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val width = width.toFloat()
        val height = height.toFloat()
        if (width <= 0f || height <= 0f) return

        val count = BAR_COUNT
        val gap = width * 0.12f
        val barWidth = (width - gap * (count - 1)) / count
        val radius = minOf(barWidth, height) * 0.28f
        val active = level
        val color = when (level) {
            4 -> Color.parseColor("#4CAF50")
            3 -> Color.parseColor("#8BC34A")
            2 -> Color.parseColor("#FFA726")
            1 -> Color.parseColor("#EF5350")
            else -> Color.parseColor("#9E9E9E")
        }
        for (index in 0 until count) {
            val barHeight = height * (0.4f + 0.2f * index)
            val left = index * (barWidth + gap)
            val rect = RectF(left, height - barHeight, left + barWidth, height)
            paint.color = color
            paint.alpha = if (index < active) 255 else if (level == 0) 70 else 60
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }

    private companion object {
        const val BAR_COUNT = 4
    }
}
