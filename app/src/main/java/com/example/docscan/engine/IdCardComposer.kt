package com.example.docscan.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.PointF2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Configuration for composing front and back ISO ID-1 cards (`85.6 × 54.0 mm`) onto a single
 * ISO A4 portrait sheet (`210.0 × 297.0 mm`).
 */
data class IdCardA4Config(
    val scalePercent: Float = 100f,
    val gapMm: Float = 10f,
    val topMarginMm: Float = 22f,
    val borderExpandPercent: Float = 1.8f,
    val dpi: Int = 300,
    val filterMode: ScanFilterMode = ScanFilterMode.ORIGINAL,
    val drawCardOutline: Boolean = true
)

/**
 * Pure-Kotlin geometry & Android bitmap composer for the dedicated `IDcard - A4` workflow.
 * Leaves standard A4 document detection completely untouched.
 */
object IdCardComposer {

    const val A4_WIDTH_MM = 210.0f
    const val A4_HEIGHT_MM = 297.0f
    const val CARD_WIDTH_MM = 85.6f
    const val CARD_HEIGHT_MM = 54.0f
    const val CARD_ASPECT = CARD_WIDTH_MM / CARD_HEIGHT_MM // ~1.585185

    data class CardSlotRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    data class SheetLayout(
        val widthPx: Int,
        val heightPx: Int,
        val frontSlot: CardSlotRect,
        val backSlot: CardSlotRect,
        val cardWidthMm: Float,
        val cardHeightMm: Float
    )

    fun mmToPx(mm: Float, dpi: Int): Float = mm * dpi.toFloat() / 25.4f

    /** Computes exact pixel layout for an A4 portrait sheet at [dpi]. */
    fun computeSheetLayout(config: IdCardA4Config, dpi: Int = config.dpi): SheetLayout {
        val sheetW = max(210, mmToPx(A4_WIDTH_MM, dpi).roundToInt())
        val sheetH = max(297, mmToPx(A4_HEIGHT_MM, dpi).roundToInt())
        val scale = (config.scalePercent / 100f).coerceIn(0.6f, 1.5f)
        val cardWMm = CARD_WIDTH_MM * scale
        val cardHMm = CARD_HEIGHT_MM * scale
        val cardW = mmToPx(cardWMm, dpi)
        val cardH = mmToPx(cardHMm, dpi)
        val gap = mmToPx(config.gapMm.coerceIn(0f, 60f), dpi)
        val maxTop = max(0f, sheetH - (cardH * 2f + gap) - mmToPx(6f, dpi))
        val top = mmToPx(config.topMarginMm.coerceIn(0f, 100f), dpi).coerceIn(0f, maxTop)
        val left = (sheetW - cardW) * 0.5f

        val front = CardSlotRect(left, top, left + cardW, top + cardH)
        val back = CardSlotRect(left, top + cardH + gap, left + cardW, top + cardH + gap + cardH)
        return SheetLayout(
            widthPx = sheetW,
            heightPx = sheetH,
            frontSlot = front,
            backSlot = back,
            cardWidthMm = cardWMm,
            cardHeightMm = cardHMm
        )
    }

    /**
     * Expands a detected card quad outward along edge normals by [expandPercent] (default 1.8%),
     * preserving rounded corners on CCCD, driver licenses, and bank cards without clipping edges.
     */
    fun expandQuadOutward(
        quad: DocumentQuad,
        expandPercent: Float,
        imageWidth: Int,
        imageHeight: Int
    ): DocumentQuad {
        val norm = quad.normalizedOrder()
        val frac = (expandPercent / 100f).coerceIn(0f, 0.12f)
        if (frac <= 0.0001f) {
            return clampQuad(norm, imageWidth, imageHeight)
        }

        val cx = (norm.tl.x + norm.tr.x + norm.br.x + norm.bl.x) * 0.25f
        val cy = (norm.tl.y + norm.tr.y + norm.br.y + norm.bl.y) * 0.25f
        val avgW = (dist(norm.tl, norm.tr) + dist(norm.bl, norm.br)) * 0.5f
        val avgH = (dist(norm.tr, norm.br) + dist(norm.tl, norm.bl)) * 0.5f
        if (avgW < 4f || avgH < 4f) return clampQuad(norm, imageWidth, imageHeight)

        // Offset top/bottom lines by frac * avgH, left/right lines by frac * avgW
        val offTop = avgH * frac
        val offBot = avgH * frac
        val offLeft = avgW * frac
        val offRight = avgW * frac

        val lTop = offsetEdgeLine(norm.tl, norm.tr, cx, cy, offTop)
        val lRight = offsetEdgeLine(norm.tr, norm.br, cx, cy, offRight)
        val lBot = offsetEdgeLine(norm.br, norm.bl, cx, cy, offBot)
        val lLeft = offsetEdgeLine(norm.bl, norm.tl, cx, cy, offLeft)

        val newTl = intersectLines(lLeft, lTop) ?: radialPush(norm.tl, cx, cy, frac)
        val newTr = intersectLines(lTop, lRight) ?: radialPush(norm.tr, cx, cy, frac)
        val newBr = intersectLines(lRight, lBot) ?: radialPush(norm.br, cx, cy, frac)
        val newBl = intersectLines(lBot, lLeft) ?: radialPush(norm.bl, cx, cy, frac)

        return clampQuad(
            DocumentQuad(
                tl = newTl,
                tr = newTr,
                br = newBr,
                bl = newBl,
                confidence = norm.confidence,
                sideScores = norm.sideScores
            ),
            imageWidth,
            imageHeight
        )
    }

    private data class Line2D(val px: Float, val py: Float, val dx: Float, val dy: Float)

    private fun offsetEdgeLine(a: PointF2, b: PointF2, cx: Float, cy: Float, offset: Float): Line2D {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val len = hypot(dx, dy).coerceAtLeast(1e-4f)
        // Unit normal candidate
        var nx = -dy / len
        var ny = dx / len
        val mx = (a.x + b.x) * 0.5f
        val my = (a.y + b.y) * 0.5f
        // Ensure normal points outward (away from centroid)
        if (nx * (mx - cx) + ny * (my - cy) < 0f) {
            nx = -nx
            ny = -ny
        }
        return Line2D(a.x + nx * offset, a.y + ny * offset, dx / len, dy / len)
    }

    private fun intersectLines(l1: Line2D, l2: Line2D): PointF2? {
        val denom = l1.dx * l2.dy - l1.dy * l2.dx
        if (kotlin.math.abs(denom) < 1e-4f) return null
        val t = ((l2.px - l1.px) * l2.dy - (l2.py - l1.py) * l2.dx) / denom
        return PointF2(l1.px + t * l1.dx, l1.py + t * l1.dy)
    }

    private fun radialPush(p: PointF2, cx: Float, cy: Float, frac: Float): PointF2 {
        val vx = p.x - cx
        val vy = p.y - cy
        return PointF2(p.x + vx * frac * 1.4f, p.y + vy * frac * 1.4f)
    }

    private fun clampQuad(q: DocumentQuad, w: Int, h: Int): DocumentQuad {
        val maxX = max(1f, (w - 1).toFloat())
        val maxY = max(1f, (h - 1).toFloat())
        fun c(p: PointF2) = PointF2(p.x.coerceIn(0f, maxX), p.y.coerceIn(0f, maxY))
        return q.copy(tl = c(q.tl), tr = c(q.tr), br = c(q.br), bl = c(q.bl))
    }

    private fun dist(a: PointF2, b: PointF2): Float = hypot(b.x - a.x, b.y - a.y)

    /**
     * Warps a single ID card photo to an exact landscape ISO ID-1 rectangle (`85.6 × 54.0` ratio)
     * with outward border expansion so rounded corners remain intact.
     */
    fun warpIdCardToStandard(
        rawBmp: Bitmap,
        detectedQuad: DocumentQuad?,
        expandPercent: Float = 1.8f,
        rotationDegrees: Int = 0,
        targetWidthPx: Int = 1011
    ): Bitmap {
        val w = max(200, targetWidthPx)
        val h = max(126, (w / CARD_ASPECT).roundToInt())

        val sourceForWarp = if (detectedQuad != null) {
            val expanded = expandQuadOutward(detectedQuad, expandPercent, rawBmp.width, rawBmp.height)
            val topW = dist(expanded.tl, expanded.tr)
            val botW = dist(expanded.bl, expanded.br)
            val leftH = dist(expanded.tl, expanded.bl)
            val rightH = dist(expanded.tr, expanded.br)
            val isPortraitCard = max(leftH, rightH) > max(topW, botW) * 1.05f

            val dstW = if (isPortraitCard) h else w
            val dstH = if (isPortraitCard) w else h
            val warped = warpExactSize(rawBmp, expanded, dstW, dstH)
            if (isPortraitCard) {
                ScanImageHelper.rotateBitmap(warped, 90).also {
                    if (it !== warped && !warped.isRecycled) warped.recycle()
                }
            } else {
                warped
            }
        } else {
            val centerCrop = centerCropToAspect(rawBmp, CARD_ASPECT)
            val scaled = Bitmap.createScaledBitmap(centerCrop, w, h, true)
            if (centerCrop !== rawBmp && centerCrop !== scaled && !centerCrop.isRecycled) {
                centerCrop.recycle()
            }
            scaled
        }

        val finalNormRot = ((rotationDegrees % 360) + 360) % 360
        if (finalNormRot == 0) return sourceForWarp
        return ScanImageHelper.rotateBitmap(sourceForWarp, finalNormRot).also {
            if (it !== sourceForWarp && !sourceForWarp.isRecycled) sourceForWarp.recycle()
        }
    }

    private fun warpExactSize(src: Bitmap, quad: DocumentQuad, dstW: Int, dstH: Int): Bitmap {
        val srcW = src.width
        val srcH = src.height
        val hMat = PerspectiveWarper.solveRectToQuadHomography(dstW.toFloat(), dstH.toFloat(), quad)
            ?: return Bitmap.createScaledBitmap(src, dstW, dstH, true)

        val srcPixels = IntArray(srcW * srcH)
        src.getPixels(srcPixels, 0, srcW, 0, 0, srcW, srcH)
        val dstPixels = IntArray(dstW * dstH)
        val maxX = srcW - 1
        val maxY = srcH - 1
        val h0 = hMat[0]; val h1 = hMat[1]; val h2 = hMat[2]
        val h3 = hMat[3]; val h4 = hMat[4]; val h5 = hMat[5]
        val h6 = hMat[6]; val h7 = hMat[7]; val h8 = hMat[8]

        for (y in 0 until dstH) {
            val dy = y.toFloat()
            val rowOff = y * dstW
            var numX = h1 * dy + h2
            var numY = h4 * dy + h5
            var den = h7 * dy + h8
            for (x in 0 until dstW) {
                val invDen = if (kotlin.math.abs(den) > 1e-6f) 1f / den else 1f
                val sx = (numX * invDen).coerceIn(0f, maxX.toFloat())
                val sy = (numY * invDen).coerceIn(0f, maxY.toFloat())
                dstPixels[rowOff + x] = bilerpInt(srcPixels, srcW, maxX, maxY, sx, sy)
                numX += h0
                numY += h3
                den += h6
            }
        }
        return Bitmap.createBitmap(dstPixels, dstW, dstH, Bitmap.Config.ARGB_8888)
    }

    private fun bilerpInt(px: IntArray, w: Int, maxX: Int, maxY: Int, sx: Float, sy: Float): Int {
        val x0 = sx.toInt().coerceIn(0, maxX)
        val y0 = sy.toInt().coerceIn(0, maxY)
        val x1 = min(x0 + 1, maxX)
        val y1 = min(y0 + 1, maxY)
        val tx = ((sx - x0) * 256f).toInt().coerceIn(0, 256)
        val ty = ((sy - y0) * 256f).toInt().coerceIn(0, 256)
        val itx = 256 - tx
        val ity = 256 - ty

        val p00 = px[y0 * w + x0]
        val p10 = px[y0 * w + x1]
        val p01 = px[y1 * w + x0]
        val p11 = px[y1 * w + x1]

        val r0 = ((p00 ushr 16 and 0xFF) * itx + (p10 ushr 16 and 0xFF) * tx) shr 8
        val g0 = ((p00 ushr 8 and 0xFF) * itx + (p10 ushr 8 and 0xFF) * tx) shr 8
        val b0 = ((p00 and 0xFF) * itx + (p10 and 0xFF) * tx) shr 8

        val r1 = ((p01 ushr 16 and 0xFF) * itx + (p11 ushr 16 and 0xFF) * tx) shr 8
        val g1 = ((p01 ushr 8 and 0xFF) * itx + (p11 ushr 8 and 0xFF) * tx) shr 8
        val b1 = ((p01 and 0xFF) * itx + (p11 and 0xFF) * tx) shr 8

        val r = ((r0 * ity + r1 * ty) shr 8).coerceIn(0, 255)
        val g = ((g0 * ity + g1 * ty) shr 8).coerceIn(0, 255)
        val b = ((b0 * ity + b1 * ty) shr 8).coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun centerCropToAspect(src: Bitmap, targetAspect: Float): Bitmap {
        val sw = src.width
        val sh = src.height
        val srcAspect = sw.toFloat() / max(1, sh)
        return if (srcAspect > targetAspect) {
            val cropW = (sh * targetAspect).roundToInt().coerceIn(1, sw)
            val left = (sw - cropW) / 2
            Bitmap.createBitmap(src, left, 0, cropW, sh)
        } else {
            val cropH = (sw / targetAspect).roundToInt().coerceIn(1, sh)
            val top = (sh - cropH) / 2
            Bitmap.createBitmap(src, 0, top, sw, cropH)
        }
    }

    /**
     * Renders the complete A4 sheet with front and back card bitmaps positioned at exact
     * physical `85.6 × 54.0 mm` proportions (scaled by [config.scalePercent]).
     */
    fun composeA4Sheet(
        frontBmp: Bitmap?,
        backBmp: Bitmap?,
        config: IdCardA4Config,
        dpi: Int = config.dpi,
        drawEmptyPlaceholders: Boolean = false
    ): Bitmap {
        val layout = computeSheetLayout(config, dpi)
        val sheet = Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888)
        sheet.eraseColor(Color.WHITE)
        val canvas = Canvas(sheet)

        val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xFFB5BFC9.toInt()
            strokeWidth = max(1f, mmToPx(0.25f, dpi))
        }
        val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xFF9AA7B8.toInt()
            strokeWidth = max(1.5f, mmToPx(0.35f, dpi))
            pathEffect = DashPathEffect(floatArrayOf(mmToPx(2.2f, dpi), mmToPx(1.5f, dpi)), 0f)
        }

        fun drawSlot(bmp: Bitmap?, slot: CardSlotRect) {
            val rect = RectF(slot.left, slot.top, slot.right, slot.bottom)
            if (bmp != null && !bmp.isRecycled) {
                // Preserve aspect ratio cleanly inside slot using center-fit
                val bw = bmp.width.toFloat()
                val bh = bmp.height.toFloat()
                val s = min(rect.width() / max(1f, bw), rect.height() / max(1f, bh))
                val dw = bw * s
                val dh = bh * s
                val dst = RectF(
                    rect.centerX() - dw * 0.5f,
                    rect.centerY() - dh * 0.5f,
                    rect.centerX() + dw * 0.5f,
                    rect.centerY() + dh * 0.5f
                )
                canvas.drawBitmap(bmp, null, dst, imgPaint)
                if (config.drawCardOutline) {
                    canvas.drawRect(dst, borderPaint)
                }
            } else if (drawEmptyPlaceholders) {
                canvas.drawRect(rect, dashPaint)
            }
        }

        drawSlot(frontBmp, layout.frontSlot)
        drawSlot(backBmp, layout.backSlot)
        return sheet
    }
}
