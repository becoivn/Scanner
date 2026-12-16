package com.example.docscan.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.example.docscan.model.PdfHighlight
import com.example.docscan.model.PdfTextSpan
import com.example.docscan.model.mapRotatedNormToSource
import com.example.docscan.model.mapSourceRectToRotated
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Interactive PDF page canvas supporting:
 * - Crisp rotated Bitmap rendering
 * - Pinch-to-zoom & pan + double-tap zoom toggle
 * - Touch-drag highlighter stroke creation mapped accurately into unrotated page space
 * - Search match overlay boxes
 */
class PdfPageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density

    private var pageBitmap: Bitmap? = null
    private var rotationDegrees: Int = 0
    private var highlights: List<PdfHighlight> = emptyList()
    private var searchSpans: List<PdfTextSpan> = emptyList()
    private var focusedSpan: PdfTextSpan? = null

    var highlightMode: Boolean = false
        set(value) {
            field = value
            dragRectNorm = null
            invalidate()
        }
    var activeHighlightColor: Int = 0x72FFE033
    var onHighlightCommitted: ((RectF) -> Unit)? = null

    private var userZoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var dragStartNormX = 0f
    private var dragStartNormY = 0f
    private var dragRectNorm: RectF? = null

    private val drawMatrix = Matrix()
    private val pageDisplayRect = RectF()
    private val tmpRect = RectF()

    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val paperShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55000000
        style = Paint.Style.FILL
    }
    private val paperBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.FILL
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val searchFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x5500BCD4
        style = Paint.Style.FILL
    }
    private val searchActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99FF9800.toInt()
        style = Paint.Style.FILL
    }
    private val searchStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF9800.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            userZoom = (userZoom * detector.scaleFactor).coerceIn(1f, 3.6f)
            if (userZoom <= 1.02f) {
                userZoom = 1f
                panX = 0f
                panY = 0f
            }
            clampPan()
            invalidate()
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (highlightMode) return false
            if (userZoom > 1.25f) {
                userZoom = 1f
                panX = 0f
                panY = 0f
            } else {
                userZoom = 2.1f
            }
            clampPan()
            invalidate()
            return true
        }

        override fun onScroll(
            e1: MotionEvent?,
            e2: MotionEvent,
            distanceX: Float,
            distanceY: Float
        ): Boolean {
            if (highlightMode || userZoom <= 1.02f) return false
            panX -= distanceX
            panY -= distanceY
            clampPan()
            invalidate()
            return true
        }
    })

    fun setPageContent(
        bitmap: Bitmap?,
        rotationDeg: Int,
        pageHighlights: List<PdfHighlight>,
        matches: List<PdfTextSpan>,
        activeMatch: PdfTextSpan?,
        resetZoom: Boolean = false
    ) {
        pageBitmap = bitmap
        rotationDegrees = ((rotationDeg % 360) + 360) % 360
        highlights = pageHighlights
        searchSpans = matches
        focusedSpan = activeMatch
        if (resetZoom) {
            userZoom = 1f
            panX = 0f
            panY = 0f
        }
        dragRectNorm = null
        invalidate()
    }

    fun clear() {
        pageBitmap = null
        highlights = emptyList()
        searchSpans = emptyList()
        focusedSpan = null
        dragRectNorm = null
        invalidate()
    }

    private fun clampPan() {
        val maxPanX = width * (userZoom - 1f) * 0.55f
        val maxPanY = height * (userZoom - 1f) * 0.55f
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)
    }

    private fun computePageDisplayRect() {
        val bmp = pageBitmap ?: run {
            pageDisplayRect.setEmpty()
            return
        }
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 1f || vh <= 1f) return

        val pad = 16f * density
        val availW = (vw - pad * 2f).coerceAtLeast(32f)
        val availH = (vh - pad * 2f).coerceAtLeast(32f)
        val swap = rotationDegrees == 90 || rotationDegrees == 270
        val effW = (if (swap) bmp.height else bmp.width).toFloat().coerceAtLeast(1f)
        val effH = (if (swap) bmp.width else bmp.height).toFloat().coerceAtLeast(1f)

        val baseScale = min(availW / effW, availH / effH) * userZoom
        val drawW = effW * baseScale
        val drawH = effH * baseScale
        val cx = vw * 0.5f + panX
        val cy = vh * 0.5f + panY
        pageDisplayRect.set(cx - drawW * 0.5f, cy - drawH * 0.5f, cx + drawW * 0.5f, cy + drawH * 0.5f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = pageBitmap ?: return
        if (bmp.isRecycled) return
        computePageDisplayRect()
        if (pageDisplayRect.isEmpty) return

        val shadowOff = 4f * density
        tmpRect.set(
            pageDisplayRect.left + shadowOff,
            pageDisplayRect.top + shadowOff,
            pageDisplayRect.right + shadowOff,
            pageDisplayRect.bottom + shadowOff
        )
        canvas.drawRect(tmpRect, paperShadowPaint)
        canvas.drawRect(pageDisplayRect, paperBgPaint)

        val swap = rotationDegrees == 90 || rotationDegrees == 270
        val effW = (if (swap) bmp.height else bmp.width).toFloat()
        val effH = (if (swap) bmp.width else bmp.height).toFloat()
        val scale = pageDisplayRect.width() / effW.coerceAtLeast(1f)

        drawMatrix.reset()
        drawMatrix.postTranslate(-bmp.width * 0.5f, -bmp.height * 0.5f)
        drawMatrix.postRotate(rotationDegrees.toFloat())
        drawMatrix.postScale(scale, scale)
        drawMatrix.postTranslate(pageDisplayRect.centerX(), pageDisplayRect.centerY())
        canvas.drawBitmap(bmp, drawMatrix, bmpPaint)

        val w = pageDisplayRect.width()
        val h = pageDisplayRect.height()
        val r = 4f * density

        // Stored highlights (mapped from unrotated space to rotated view space)
        for (hl in highlights) {
            val mapped = mapSourceRectToRotated(hl.left, hl.top, hl.right, hl.bottom, rotationDegrees)
            tmpRect.set(
                pageDisplayRect.left + mapped[0] * w,
                pageDisplayRect.top + mapped[1] * h,
                pageDisplayRect.left + mapped[2] * w,
                pageDisplayRect.top + mapped[3] * h
            )
            highlightPaint.color = hl.colorArgb
            canvas.drawRoundRect(tmpRect, r, r, highlightPaint)
        }

        // Search match overlays
        for (span in searchSpans) {
            val mapped = mapSourceRectToRotated(span.left, span.top, span.right, span.bottom, rotationDegrees)
            tmpRect.set(
                pageDisplayRect.left + mapped[0] * w - 2f * density,
                pageDisplayRect.top + mapped[1] * h - 2f * density,
                pageDisplayRect.left + mapped[2] * w + 2f * density,
                pageDisplayRect.top + mapped[3] * h + 2f * density
            )
            val isFocused = span == focusedSpan
            canvas.drawRoundRect(tmpRect, r, r, if (isFocused) searchActivePaint else searchFillPaint)
            if (isFocused) {
                canvas.drawRoundRect(tmpRect, r, r, searchStrokePaint)
            }
        }

        // Live drag preview while highlighting
        dragRectNorm?.let { dr ->
            tmpRect.set(
                pageDisplayRect.left + dr.left * w,
                pageDisplayRect.top + dr.top * h,
                pageDisplayRect.left + dr.right * w,
                pageDisplayRect.top + dr.bottom * h
            )
            highlightPaint.color = activeHighlightColor
            canvas.drawRoundRect(tmpRect, r, r, highlightPaint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!highlightMode) {
            scaleDetector.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)
            return true
        }

        computePageDisplayRect()
        if (pageDisplayRect.isEmpty) return true

        val nx = ((event.x - pageDisplayRect.left) / pageDisplayRect.width().coerceAtLeast(1f)).coerceIn(0f, 1f)
        val ny = ((event.y - pageDisplayRect.top) / pageDisplayRect.height().coerceAtLeast(1f)).coerceIn(0f, 1f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartNormX = nx
                dragStartNormY = ny
                dragRectNorm = RectF(nx, ny, nx, ny)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val minStripH = 0.022f
                val l = min(dragStartNormX, nx)
                val r = max(dragStartNormX, nx)
                var t = min(dragStartNormY, ny)
                var b = max(dragStartNormY, ny)
                if (b - t < minStripH) {
                    val mid = (t + b) * 0.5f
                    t = (mid - minStripH * 0.5f).coerceIn(0f, 1f - minStripH)
                    b = (t + minStripH).coerceIn(0f, 1f)
                }
                dragRectNorm = RectF(l, t, r, b)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val rectRot = dragRectNorm
                dragRectNorm = null
                if (rectRot != null && abs(rectRot.right - rectRot.left) >= 0.02f) {
                    val p1 = mapRotatedNormToSource(rectRot.left, rectRot.top, rotationDegrees)
                    val p2 = mapRotatedNormToSource(rectRot.right, rectRot.bottom, rotationDegrees)
                    val unrotated = RectF(
                        min(p1.first, p2.first),
                        min(p1.second, p2.second),
                        max(p1.first, p2.first),
                        max(p1.second, p2.second)
                    )
                    onHighlightCommitted?.invoke(unrotated)
                }
                invalidate()
            }
        }
        return true
    }
}
