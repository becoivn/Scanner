package com.example.docscan.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * Tactile camera shutter button with an animated circular progress ring
 * indicating Auto-Capture lock countdown.
 */
class ShutterButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density

    private val outerTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = 4f * density
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF3B82F6.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 4.5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val innerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.FILL
    }
    private val innerReadyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF2553E8.toInt()
        style = Paint.Style.FILL
    }
    private val arcBounds = RectF()

    var autoProgress: Float = 0f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    var isLocked: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val outerR = min(width, height) * 0.5f - 5f * density
        if (outerR <= 0f) return

        canvas.drawCircle(cx, cy, outerR, outerTrackPaint)
        if (autoProgress > 0.01f) {
            arcBounds.set(cx - outerR, cy - outerR, cx + outerR, cy + outerR)
            canvas.drawArc(arcBounds, -90f, autoProgress * 360f, false, progressPaint)
        }

        val innerR = outerR - 7f * density
        val scale = if (isPressed) 0.90f else 1f
        canvas.drawCircle(cx, cy, innerR * scale, if (isLocked) innerReadyPaint else innerFillPaint)
    }
}
