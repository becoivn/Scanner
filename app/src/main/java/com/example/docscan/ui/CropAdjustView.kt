package com.example.docscan.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.PointF2
import kotlin.math.hypot
import kotlin.math.min

/**
 * Interactive 4-corner adjustment overlay over a captured or imported document Bitmap.
 * Supports dragging any corner with a circular magnifier loupe for precision edge alignment.
 */
class CropAdjustView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val touchSlopRadius = 36f * density
    private val loupeRadius = 56f * density

    private var bitmap: Bitmap? = null
    private var bitmapShader: BitmapShader? = null
    private val shaderMatrix = Matrix()

    // Corners stored in bitmap pixel coordinates [tl, tr, br, bl]
    private val corners = Array(4) { PointF2(0f, 0f) }
    private var activeHandle = -1

    private var imgScale = 1f
    private var imgOffsetX = 0f
    private var imgOffsetY = 0f

    private val dimMaskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x88000000.toInt()
        style = Paint.Style.FILL
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF3B82F6.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF2553E8.toInt()
        style = Paint.Style.FILL
    }
    private val handleRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    private val loupePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val loupeCrossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC60A5FA.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }
    private val maskPath = Path().apply { fillType = Path.FillType.EVEN_ODD }
    private val quadPath = Path()

    fun clear() {
        bitmap = null
        bitmapShader = null
        loupePaint.shader = null
        activeHandle = -1
        invalidate()
    }

    fun setImageAndQuad(bmp: Bitmap, initialQuad: DocumentQuad?) {
        bitmap = bmp
        bitmapShader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        loupePaint.shader = bitmapShader

        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        val q = initialQuad?.normalizedOrder() ?: DocumentQuad(
            tl = PointF2(w * 0.12f, h * 0.12f),
            tr = PointF2(w * 0.88f, h * 0.12f),
            br = PointF2(w * 0.88f, h * 0.88f),
            bl = PointF2(w * 0.12f, h * 0.88f)
        )
        corners[0] = clampPoint(q.tl, w, h)
        corners[1] = clampPoint(q.tr, w, h)
        corners[2] = clampPoint(q.br, w, h)
        corners[3] = clampPoint(q.bl, w, h)
        activeHandle = -1
        invalidate()
    }

    fun currentQuad(): DocumentQuad = DocumentQuad(
        tl = corners[0],
        tr = corners[1],
        br = corners[2],
        bl = corners[3]
    ).normalizedOrder()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = bitmap ?: return
        if (width <= 0 || height <= 0) return

        val pad = 16f * density
        val availW = (width - pad * 2f).coerceAtLeast(1f)
        val availH = (height - pad * 2f).coerceAtLeast(1f)
        imgScale = min(availW / bmp.width, availH / bmp.height)
        val drawnW = bmp.width * imgScale
        val drawnH = bmp.height * imgScale
        imgOffsetX = (width - drawnW) * 0.5f
        imgOffsetY = (height - drawnH) * 0.5f

        canvas.save()
        canvas.translate(imgOffsetX, imgOffsetY)
        canvas.scale(imgScale, imgScale)
        canvas.drawBitmap(bmp, 0f, 0f, null)
        canvas.restore()

        val vPts = Array(4) { i ->
            PointF2(imgOffsetX + corners[i].x * imgScale, imgOffsetY + corners[i].y * imgScale)
        }

        // Darken outside the selected document polygon
        maskPath.reset()
        maskPath.addRect(imgOffsetX, imgOffsetY, imgOffsetX + drawnW, imgOffsetY + drawnH, Path.Direction.CW)
        maskPath.moveTo(vPts[0].x, vPts[0].y)
        for (i in 1..3) maskPath.lineTo(vPts[i].x, vPts[i].y)
        maskPath.close()
        canvas.drawPath(maskPath, dimMaskPaint)

        quadPath.reset()
        quadPath.moveTo(vPts[0].x, vPts[0].y)
        for (i in 1..3) quadPath.lineTo(vPts[i].x, vPts[i].y)
        quadPath.close()
        canvas.drawPath(quadPath, linePaint)

        for (i in 0 until 4) {
            val r = if (i == activeHandle) 13f * density else 10f * density
            canvas.drawCircle(vPts[i].x, vPts[i].y, r, handleFill)
            canvas.drawCircle(vPts[i].x, vPts[i].y, r, handleRing)
        }

        // Draw magnified corner loupe when dragging a handle
        if (activeHandle in 0..3 && bitmapShader != null) {
            val pt = corners[activeHandle]
            val viewPt = vPts[activeHandle]
            val cx = if (viewPt.x < width * 0.5f) width - loupeRadius - 20f * density else loupeRadius + 20f * density
            val cy = loupeRadius + 24f * density
            val zoom = maxOf(imgScale * 2.4f, 1.8f)

            shaderMatrix.reset()
            shaderMatrix.setTranslate(-pt.x, -pt.y)
            shaderMatrix.postScale(zoom, zoom)
            shaderMatrix.postTranslate(cx, cy)
            bitmapShader?.setLocalMatrix(shaderMatrix)

            canvas.drawCircle(cx, cy, loupeRadius, loupePaint)
            canvas.drawCircle(cx, cy, loupeRadius, handleRing)
            val cross = 14f * density
            canvas.drawLine(cx - cross, cy, cx + cross, cy, loupeCrossPaint)
            canvas.drawLine(cx, cy - cross, cx, cy + cross, loupeCrossPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val bmp = bitmap ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                var bestIdx = -1
                var bestDist = touchSlopRadius
                for (i in 0 until 4) {
                    val vx = imgOffsetX + corners[i].x * imgScale
                    val vy = imgOffsetY + corners[i].y * imgScale
                    val d = hypot(event.x - vx, event.y - vy)
                    if (d < bestDist) {
                        bestDist = d
                        bestIdx = i
                    }
                }
                activeHandle = bestIdx
                if (activeHandle >= 0) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    invalidate()
                    return true
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (activeHandle in 0..3) {
                    val bx = (event.x - imgOffsetX) / imgScale
                    val by = (event.y - imgOffsetY) / imgScale
                    corners[activeHandle] = clampPoint(PointF2(bx, by), bmp.width.toFloat(), bmp.height.toFloat())
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (activeHandle >= 0) {
                    activeHandle = -1
                    parent?.requestDisallowInterceptTouchEvent(false)
                    invalidate()
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    private fun clampPoint(p: PointF2, w: Float, h: Float): PointF2 =
        PointF2(p.x.coerceIn(0f, w), p.y.coerceIn(0f, h))
}
