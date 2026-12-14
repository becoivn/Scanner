package com.example.docscan.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import com.example.docscan.engine.TrackingState
import com.example.docscan.model.CoordinateMapper
import com.example.docscan.model.CropBounds
import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.FrameMappingSpec
import com.example.docscan.model.PreviewScaleMode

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
        val scaleMode: PreviewScaleMode
    )

    private val density = resources.displayMetrics.density

    private val lockedLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF20D68A.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.75f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val holdingLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC7BEBC0.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.25f * density
        strokeJoin = Paint.Join.ROUND
        pathEffect = DashPathEffect(floatArrayOf(10f * density, 6f * density), 0f)
    }
    private val acquiringLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99FFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.75f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val rawDebugLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFB300.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val lockedShade = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x2E20D68A
        style = Paint.Style.FILL
    }
    private val holdingShade = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x1A7BEBC0
        style = Paint.Style.FILL
    }
    private val cornerDot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF20D68A.toInt()
        style = Paint.Style.FILL
    }
    private val path = Path()
    private val rawPath = Path()

    @Volatile
    private var state: RenderState? = null

    fun update(
        q: DocumentQuad?,
        sourceWidth: Int,
        sourceHeight: Int,
        rotation: Int = 0,
        cropRect: Rect? = null,
        isMirrored: Boolean = false,
        trackingState: TrackingState = TrackingState.LOCKED,
        rawQuad: DocumentQuad? = null,
        scaleMode: PreviewScaleMode = PreviewScaleMode.FILL_CENTER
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
                scaleMode = scaleMode
            )
        } else {
            null
        }
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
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

        when (s.trackingState) {
            TrackingState.LOCKED -> {
                canvas.drawPath(path, lockedShade)
                canvas.drawPath(path, lockedLine)
                val dotRadius = 5f * density
                for (pt in pts) {
                    canvas.drawCircle(pt.x, pt.y, dotRadius, cornerDot)
                }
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
}
