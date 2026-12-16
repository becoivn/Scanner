package com.example.docscan.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import com.example.docscan.engine.TrackingState
import com.example.docscan.model.CoordinateMapper
import com.example.docscan.model.CropBounds
import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.FrameMappingSpec
import com.example.docscan.model.PointF2
import com.example.docscan.model.PreviewScaleMode
import kotlin.math.hypot

class QuadOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private data class RenderState(
        val quad: DocumentQuad?,
        val rawQuad: DocumentQuad?,
        val frameWidth: Int,
        val frameHeight: Int,
        val crop: CropBounds,
        val rotationDegrees: Int,
        val isMirrored: Boolean,
        val trackingState: TrackingState,
        val scaleMode: PreviewScaleMode,
        val isPinned: Boolean
    )

    private val density = resources.displayMetrics.density

    private val lockedLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF3B82F6.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val cornerBracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF60A5FA.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 4.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val holdingLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC93C5FD.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.1f * density
        strokeJoin = Paint.Join.ROUND
        pathEffect = DashPathEffect(floatArrayOf(10f * density, 6f * density), 0f)
    }
    private val acquiringLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAAFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val rawDebugLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFB300.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val lockedShade = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x263B82F6
        style = Paint.Style.FILL
    }
    private val holdingShade = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x1693C5FD
        style = Paint.Style.FILL
    }
    private val pinnedLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFC107.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 3.0f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val pinnedShade = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x26FFC107
        style = Paint.Style.FILL
    }
    private val pinnedBracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFC107.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 4.8f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val cornerDot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.FILL
    }
    private val focusRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFEFF6FF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val path = Path()
    private val rawPath = Path()

    @Volatile
    private var state: RenderState? = null

    private var focusX = 0f
    private var focusY = 0f
    private var focusShownAtMs = 0L

    fun showFocusRing(x: Float, y: Float) {
        focusX = x
        focusY = y
        focusShownAtMs = SystemClock.elapsedRealtime()
        postInvalidateOnAnimation()
    }

    fun update(
        q: DocumentQuad?,
        sourceWidth: Int,
        sourceHeight: Int,
        rotation: Int = 0,
        cropRect: Rect? = null,
        isMirrored: Boolean = false,
        trackingState: TrackingState = TrackingState.LOCKED,
        rawQuad: DocumentQuad? = null,
        scaleMode: PreviewScaleMode = PreviewScaleMode.FILL_CENTER,
        isPinned: Boolean = false
    ) {
        state = if ((q != null || rawQuad != null) && sourceWidth > 0 && sourceHeight > 0) {
            val crop = if (cropRect != null && !cropRect.isEmpty) {
                CropBounds(cropRect.left, cropRect.top, cropRect.right, cropRect.bottom)
            } else {
                CropBounds(0, 0, sourceWidth, sourceHeight)
            }
            RenderState(
                quad = q,
                rawQuad = rawQuad,
                frameWidth = sourceWidth,
                frameHeight = sourceHeight,
                crop = crop,
                rotationDegrees = rotation,
                isMirrored = isMirrored,
                trackingState = trackingState,
                scaleMode = scaleMode,
                isPinned = isPinned
            )
        } else {
            null
        }
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        drawFocusRing(canvas)

        val s = state ?: return
        if (width <= 0 || height <= 0) return

        val spec = FrameMappingSpec(
            frameWidth = s.frameWidth,
            frameHeight = s.frameHeight,
            crop = s.crop,
            rotationDegrees = s.rotationDegrees,
            viewWidth = width,
            viewHeight = height,
            isMirrored = s.isMirrored,
            scaleMode = s.scaleMode
        )

        s.rawQuad?.let { raw ->
            val mappedRaw = CoordinateMapper.mapQuad(raw, spec).points()
            rawPath.reset()
            rawPath.moveTo(mappedRaw[0].x, mappedRaw[0].y)
            for (i in 1..3) rawPath.lineTo(mappedRaw[i].x, mappedRaw[i].y)
            rawPath.close()
            canvas.drawPath(rawPath, rawDebugLine)
        }

        val stabilized = s.quad ?: return
        val pts = CoordinateMapper.mapQuad(stabilized, spec).points()

        path.reset()
        path.moveTo(pts[0].x, pts[0].y)
        for (i in 1..3) path.lineTo(pts[i].x, pts[i].y)
        path.close()

        if (s.isPinned) {
            canvas.drawPath(path, pinnedShade)
            canvas.drawPath(path, pinnedLine)
            drawCornerBrackets(canvas, pts, pinnedBracketPaint)
            return
        }

        when (s.trackingState) {
            TrackingState.LOCKED -> {
                canvas.drawPath(path, lockedShade)
                canvas.drawPath(path, lockedLine)
                drawCornerBrackets(canvas, pts, cornerBracketPaint)
            }
            TrackingState.HOLDING -> {
                canvas.drawPath(path, holdingShade)
                canvas.drawPath(path, holdingLine)
            }
            TrackingState.ACQUIRING -> {
                canvas.drawPath(path, acquiringLine)
            }
            TrackingState.SEARCHING -> Unit
        }
    }

    private fun drawCornerBrackets(canvas: Canvas, pts: List<PointF2>, paint: Paint) {
        val bracketLen = 22f * density
        val dotRadius = 3.5f * density
        for (i in 0 until 4) {
            val curr = pts[i]
            val prev = pts[(i + 3) and 3]
            val next = pts[(i + 1) and 3]

            drawSegmentToward(canvas, curr, prev, bracketLen, paint)
            drawSegmentToward(canvas, curr, next, bracketLen, paint)
            canvas.drawCircle(curr.x, curr.y, dotRadius, cornerDot)
        }
    }

    private fun drawSegmentToward(canvas: Canvas, from: PointF2, toward: PointF2, maxLen: Float, paint: Paint) {
        val dx = toward.x - from.x
        val dy = toward.y - from.y
        val len = hypot(dx, dy).coerceAtLeast(1f)
        val seg = minOf(maxLen, len * 0.28f)
        canvas.drawLine(
            from.x,
            from.y,
            from.x + (dx / len) * seg,
            from.y + (dy / len) * seg,
            paint
        )
    }

    private fun drawFocusRing(canvas: Canvas) {
        if (focusShownAtMs == 0L) return
        val elapsed = SystemClock.elapsedRealtime() - focusShownAtMs
        if (elapsed > 900L) {
            focusShownAtMs = 0L
            return
        }
        val t = elapsed / 900f
        focusRingPaint.alpha = ((1f - t) * 230).toInt().coerceIn(0, 255)
        val radius = (34f - 8f * minOf(1f, t * 2.5f)) * density
        canvas.drawCircle(focusX, focusY, radius, focusRingPaint)
        postInvalidateOnAnimation()
    }
}
