package com.example.docscan.engine

import android.graphics.Bitmap
import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.PointF2
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class ScanFilterMode {
    ORIGINAL,
    ENHANCED,
    BLACK_WHITE
}

/**
 * Pure Kotlin 4-point projective homography warper and document tone processor.
 * - Maps destination rectangular coordinates -> source quad coordinates via 8x8 linear solver.
 * - Uses bilinear interpolation for crisp dewarped text edges.
 * - Provides shadow-resilient integral-image adaptive thresholding for B&W scans.
 */
object PerspectiveWarper {

    /**
     * Computes 3x3 homography matrix (row-major 9 floats) mapping
     * rectangle (0,0)-(dstW,0)-(dstW,dstH)-(0,dstH) -> [quad] (tl, tr, br, bl).
     */
    fun solveRectToQuadHomography(
        dstW: Float,
        dstH: Float,
        quad: DocumentQuad
    ): FloatArray? {
        val q = quad.normalizedOrder()
        val src = floatArrayOf(
            0f, 0f,
            dstW, 0f,
            dstW, dstH,
            0f, dstH
        )
        val dst = floatArrayOf(
            q.tl.x, q.tl.y,
            q.tr.x, q.tr.y,
            q.br.x, q.br.y,
            q.bl.x, q.bl.y
        )

        // Build 8x9 augmented matrix for A * h = b (h[8] = 1)
        val a = Array(8) { FloatArray(9) }
        for (i in 0 until 4) {
            val x = src[i * 2]
            val y = src[i * 2 + 1]
            val u = dst[i * 2]
            val v = dst[i * 2 + 1]

            val r1 = a[i * 2]
            r1[0] = x; r1[1] = y; r1[2] = 1f
            r1[3] = 0f; r1[4] = 0f; r1[5] = 0f
            r1[6] = -u * x; r1[7] = -u * y; r1[8] = u

            val r2 = a[i * 2 + 1]
            r2[0] = 0f; r2[1] = 0f; r2[2] = 0f
            r2[3] = x; r2[4] = y; r2[5] = 1f
            r2[6] = -v * x; r2[7] = -v * y; r2[8] = v
        }

        // Gaussian elimination with partial pivoting
        for (col in 0 until 8) {
            var pivotRow = col
            var maxVal = abs(a[col][col])
            for (r in col + 1 until 8) {
                val v = abs(a[r][col])
                if (v > maxVal) {
                    maxVal = v
                    pivotRow = r
                }
            }
            if (maxVal < 1e-7f) return null
            if (pivotRow != col) {
                val tmp = a[col]
                a[col] = a[pivotRow]
                a[pivotRow] = tmp
            }
            val pivot = a[col][col]
            for (c in col..8) {
                a[col][c] /= pivot
            }
            for (r in 0 until 8) {
                if (r == col) continue
                val factor = a[r][col]
                if (factor != 0f) {
                    for (c in col..8) {
                        a[r][c] -= factor * a[col][c]
                    }
                }
            }
        }

        return floatArrayOf(
            a[0][8], a[1][8], a[2][8],
            a[3][8], a[4][8], a[5][8],
            a[6][8], a[7][8], 1f
        )
    }

    fun applyHomography(h: FloatArray, x: Float, y: Float): PointF2 {
        val w = h[6] * x + h[7] * y + h[8]
        val invW = if (abs(w) < 1e-6f) 1f else 1f / w
        return PointF2(
            x = (h[0] * x + h[1] * y + h[2]) * invW,
            y = (h[3] * x + h[4] * y + h[5]) * invW
        )
    }

    /**
     * Estimates output dimensions (width, height) from quad edge lengths.
     * When [forceA4] is true, snaps dimensions to ISO A4 aspect ratio (1 : 1.4142) matching orientation.
     */
    fun estimateOutputSize(
        quad: DocumentQuad,
        maxSide: Int = 1600,
        forceA4: Boolean = false
    ): Pair<Int, Int> {
        val q = quad.normalizedOrder()
        val wTop = hypot(q.tr.x - q.tl.x, q.tr.y - q.tl.y)
        val wBot = hypot(q.br.x - q.bl.x, q.br.y - q.bl.y)
        val hLeft = hypot(q.bl.x - q.tl.x, q.bl.y - q.tl.y)
        val hRight = hypot(q.br.x - q.tr.x, q.br.y - q.tr.y)

        val rawW = max(wTop, wBot).coerceAtLeast(32f)
        val rawH = max(hLeft, hRight).coerceAtLeast(32f)
        if (forceA4) {
            val shortSide = max(32, (maxSide / 1.4142135f).roundToInt())
            return if (rawW >= rawH) {
                maxSide to shortSide
            } else {
                shortSide to maxSide
            }
        }
        val scale = min(1f, maxSide.toFloat() / max(rawW, rawH))
        return max(32, (rawW * scale).roundToInt()) to max(32, (rawH * scale).roundToInt())
    }

    /** Warps the perspective quad from [source] into a rectangular flattened Bitmap. */
    fun warpQuad(
        source: Bitmap,
        quad: DocumentQuad,
        maxOutputSide: Int = 1600,
        forceA4: Boolean = false
    ): Bitmap {
        val srcW = source.width
        val srcH = source.height
        val (dstW, dstH) = estimateOutputSize(quad, maxOutputSide, forceA4)
        val h = solveRectToQuadHomography(dstW.toFloat(), dstH.toFloat(), quad)
            ?: return Bitmap.createBitmap(source)

        val srcPixels = IntArray(srcW * srcH)
        source.getPixels(srcPixels, 0, srcW, 0, 0, srcW, srcH)
        val dstPixels = IntArray(dstW * dstH)

        val h0 = h[0]; val h1 = h[1]; val h2 = h[2]
        val h3 = h[3]; val h4 = h[4]; val h5 = h[5]
        val h6 = h[6]; val h7 = h[7]; val h8 = h[8]

        for (dy in 0 until dstH) {
            val rowOff = dy * dstW
            val fy = dy.toFloat()
            val baseX = h1 * fy + h2
            val baseY = h4 * fy + h5
            val baseW = h7 * fy + h8
            for (dx in 0 until dstW) {
                val fx = dx.toFloat()
                val denom = h6 * fx + baseW
                val invW = if (abs(denom) < 1e-6f) 1f else 1f / denom
                val sx = (h0 * fx + baseX) * invW
                val sy = (h3 * fx + baseY) * invW

                val x0 = sx.toInt().coerceIn(0, srcW - 1)
                val y0 = sy.toInt().coerceIn(0, srcH - 1)
                val x1 = min(srcW - 1, x0 + 1)
                val y1 = min(srcH - 1, y0 + 1)
                val tx = (sx - x0).coerceIn(0f, 1f)
                val ty = (sy - y0).coerceIn(0f, 1f)

                val p00 = srcPixels[y0 * srcW + x0]
                val p10 = srcPixels[y0 * srcW + x1]
                val p01 = srcPixels[y1 * srcW + x0]
                val p11 = srcPixels[y1 * srcW + x1]

                dstPixels[rowOff + dx] = bilerpArgb(p00, p10, p01, p11, tx, ty)
            }
        }

        return Bitmap.createBitmap(dstPixels, dstW, dstH, Bitmap.Config.ARGB_8888)
    }

    /** Applies clean document enhancement or adaptive B&W scan filter on a flattened Bitmap. */
    fun applyFilter(source: Bitmap, mode: ScanFilterMode): Bitmap {
        if (mode == ScanFilterMode.ORIGINAL) return source
        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)

        val luma = IntArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            luma[i] = (77 * r + 150 * g + 29 * b) shr 8
        }

        // Integral image for local illumination estimation (resilient to shadows across paper)
        val stride = w + 1
        val integral = LongArray(stride * (h + 1))
        for (y in 0 until h) {
            var rowSum = 0L
            val yOff = y * w
            val intRow = (y + 1) * stride
            val prevIntRow = y * stride
            for (x in 0 until w) {
                rowSum += luma[yOff + x]
                integral[intRow + x + 1] = integral[prevIntRow + x + 1] + rowSum
            }
        }

        val radius = max(12, min(w, h) / 28)
        val out = IntArray(w * h)

        for (y in 0 until h) {
            val y0 = max(0, y - radius)
            val y1 = min(h - 1, y + radius)
            val rowOff = y * w
            for (x in 0 until w) {
                val x0 = max(0, x - radius)
                val x1 = min(w - 1, x + radius)
                val count = (x1 - x0 + 1) * (y1 - y0 + 1)
                val sum = integral[(y1 + 1) * stride + (x1 + 1)] -
                    integral[y0 * stride + (x1 + 1)] -
                    integral[(y1 + 1) * stride + x0] +
                    integral[y0 * stride + x0]
                val localMean = (sum / count).toFloat().coerceAtLeast(16f)

                val idx = rowOff + x
                val p = pixels[idx]
                if (mode == ScanFilterMode.BLACK_WHITE) {
                    val v = luma[idx].toFloat()
                    // Bradley adaptive threshold with smooth soft transition near threshold
                    val ratio = v / localMean
                    val bw = when {
                        ratio < 0.84f -> 20
                        ratio > 0.96f -> 252
                        else -> (20f + ((ratio - 0.84f) / 0.12f) * 232f).toInt()
                    }
                    out[idx] = (0xFF shl 24) or (bw shl 16) or (bw shl 8) or bw
                } else {
                    // ENHANCED: white-paper illumination normalization while keeping red stamps & blue ink vivid
                    val r0 = (p ushr 16) and 0xFF
                    val g0 = (p ushr 8) and 0xFF
                    val b0 = p and 0xFF
                    val gain = (242f / localMean).coerceIn(0.88f, 2.35f)
                    var r = (r0 * gain).toInt().coerceIn(0, 255)
                    var g = (g0 * gain).toInt().coerceIn(0, 255)
                    var b = (b0 * gain).toInt().coerceIn(0, 255)

                    val maxC = max(r0, max(g0, b0))
                    val minC = min(r0, min(g0, b0))
                    val chroma = maxC - minC
                    val lumaRatio = luma[idx] / localMean
                    // Clean white paper push only on neutral background pixels; preserve colored stamps/signatures
                    if (chroma < 22 && lumaRatio > 0.90f) {
                        r = max(r, 248)
                        g = max(g, 248)
                        b = max(b, 248)
                    } else if (r0 - max(g0, b0) > 22) {
                        // Preserve vibrant red stamp ink
                        r = max(r, (r0 * 1.18f).toInt()).coerceIn(0, 255)
                        g = (g * 0.86f).toInt().coerceIn(0, 255)
                        b = (b * 0.86f).toInt().coerceIn(0, 255)
                    } else if (b0 - r0 > 20) {
                        // Preserve crisp blue signature ink
                        b = max(b, (b0 * 1.15f).toInt()).coerceIn(0, 255)
                    }
                    out[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }

        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun bilerpArgb(c00: Int, c10: Int, c01: Int, c11: Int, tx: Float, ty: Float): Int {
        val itx = 1f - tx
        val ity = 1f - ty
        val w00 = itx * ity
        val w10 = tx * ity
        val w01 = itx * ty
        val w11 = tx * ty

        val r = (((c00 ushr 16) and 0xFF) * w00 + ((c10 ushr 16) and 0xFF) * w10 +
            ((c01 ushr 16) and 0xFF) * w01 + ((c11 ushr 16) and 0xFF) * w11).toInt()
        val g = (((c00 ushr 8) and 0xFF) * w00 + ((c10 ushr 8) and 0xFF) * w10 +
            ((c01 ushr 8) and 0xFF) * w01 + ((c11 ushr 8) and 0xFF) * w11).toInt()
        val b = ((c00 and 0xFF) * w00 + (c10 and 0xFF) * w10 +
            (c01 and 0xFF) * w01 + (c11 and 0xFF) * w11).toInt()

        return (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
    }
}
