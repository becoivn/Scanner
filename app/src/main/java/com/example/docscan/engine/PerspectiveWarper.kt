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
    AUTO_CLEAN,
    ENHANCED,
    SHARP_DOC,
    GRAYSCALE,
    BLACK_WHITE
}

/**
 * Pure Kotlin 4-point projective homography warper, illumination flattener, and CamScanner-grade
 * document enhancement filters:
 * - Maps destination rectangular coordinates -> source quad coordinates via 8x8 linear solver.
 * - Uses bilinear interpolation for crisp dewarped text edges.
 * - Uses coarse paper-background morphological dilation envelope (1/8 resolution) so uneven book
 *   folds and shadows flatten smoothly without creating dark halos around dense text.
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

    /**
     * Fits a full-frame Bitmap into an optional ISO A4 aspect container (no perspective corner warp)
     * when the user disables auto-perspective crop but still wants uniform A4 formatting.
     */
    fun fitFullFrameA4(source: Bitmap, maxOutputSide: Int = 1600): Bitmap {
        val fullQuad = DocumentQuad(
            tl = PointF2(0f, 0f),
            tr = PointF2(source.width.toFloat(), 0f),
            br = PointF2(source.width.toFloat(), source.height.toFloat()),
            bl = PointF2(0f, source.height.toFloat())
        )
        return warpQuad(source, fullQuad, maxOutputSide = maxOutputSide, forceA4 = true)
    }

    /** Applies document enhancement or CamScanner-style tone/illumination filter on a flattened Bitmap. */
    fun applyFilter(source: Bitmap, mode: ScanFilterMode): Bitmap {
        if (mode == ScanFilterMode.ORIGINAL) return source
        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = applyFilterPixels(pixels, w, h, mode)
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Pure-Kotlin ARGB pixel filter pipeline suitable for both Android Bitmaps and JVM unit tests. */
    fun applyFilterPixels(pixels: IntArray, w: Int, h: Int, mode: ScanFilterMode): IntArray {
        if (mode == ScanFilterMode.ORIGINAL || w <= 0 || h <= 0 || pixels.size < w * h) {
            return pixels.copyOf()
        }

        val n = w * h
        val luma = IntArray(n)
        for (i in 0 until n) {
            val p = pixels[i]
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            luma[i] = (77 * r + 150 * g + 29 * b) shr 8
        }

        // 1/8-resolution paper background envelope to flatten book folds & uneven shadows cleanly
        val bgGrid = estimatePaperBackgroundGrid(luma, w, h)
        val gw = bgGrid.width
        val gh = bgGrid.height
        val bgData = bgGrid.values

        // Optional crisp 3x3 unsharp luminance detail for SHARP_DOC
        val sharpenedLuma = if (mode == ScanFilterMode.SHARP_DOC) computeUnsharpLuma(luma, w, h) else luma
        val out = IntArray(n)

        for (y in 0 until h) {
            val rowOff = y * w
            val gyF = (y.toFloat() / max(1, h - 1)) * (gh - 1)
            val gy0 = gyF.toInt().coerceIn(0, gh - 1)
            val gy1 = min(gh - 1, gy0 + 1)
            val ty = (gyF - gy0).coerceIn(0f, 1f)
            val row0 = gy0 * gw
            val row1 = gy1 * gw

            for (x in 0 until w) {
                val gxF = (x.toFloat() / max(1, w - 1)) * (gw - 1)
                val gx0 = gxF.toInt().coerceIn(0, gw - 1)
                val gx1 = min(gw - 1, gx0 + 1)
                val tx = (gxF - gx0).coerceIn(0f, 1f)

                val b00 = bgData[row0 + gx0]
                val b10 = bgData[row0 + gx1]
                val b01 = bgData[row1 + gx0]
                val b11 = bgData[row1 + gx1]
                val localPaperBg = ((b00 * (1f - tx) + b10 * tx) * (1f - ty) +
                    (b01 * (1f - tx) + b11 * tx) * ty).coerceAtLeast(28f)

                val idx = rowOff + x
                val p = pixels[idx]
                val r0 = (p ushr 16) and 0xFF
                val g0 = (p ushr 8) and 0xFF
                val b0 = p and 0xFF

                out[idx] = when (mode) {
                    ScanFilterMode.ORIGINAL -> p

                    ScanFilterMode.AUTO_CLEAN -> {
                        // Balanced tone normalization: lifts dim corners subtly while keeping natural paper/photos
                        val gain = (242f / localPaperBg).coerceIn(0.94f, 1.85f)
                        val r = ((r0 * gain * 0.68f) + r0 * 0.32f).toInt().coerceIn(0, 255)
                        val g = ((g0 * gain * 0.68f) + g0 * 0.32f).toInt().coerceIn(0, 255)
                        val b = ((b0 * gain * 0.68f) + b0 * 0.32f).toInt().coerceIn(0, 255)
                        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }

                    ScanFilterMode.ENHANCED -> {
                        // Magic Color: flattens shadows, whitens paper background, boosts red stamps & blue ink
                        val gain = (248f / localPaperBg).coerceIn(0.90f, 2.55f)
                        var r = (r0 * gain).toInt().coerceIn(0, 255)
                        var g = (g0 * gain).toInt().coerceIn(0, 255)
                        var b = (b0 * gain).toInt().coerceIn(0, 255)

                        val maxC = max(r0, max(g0, b0))
                        val minC = min(r0, min(g0, b0))
                        val chroma = maxC - minC
                        val ratio = luma[idx] / localPaperBg

                        if (chroma < 26 && ratio > 0.86f) {
                            val whiteLift = ((ratio - 0.86f) / 0.14f).coerceIn(0f, 1f)
                            val target = (232 + whiteLift * 22f).toInt().coerceAtMost(254)
                            r = max(r, target)
                            g = max(g, target)
                            b = max(b, target)
                        } else if (ratio < 0.72f && chroma < 28) {
                            // Deepen dark printed text cleanly
                            r = (r * 0.76f).toInt().coerceIn(0, 255)
                            g = (g * 0.76f).toInt().coerceIn(0, 255)
                            b = (b * 0.76f).toInt().coerceIn(0, 255)
                        } else if (r0 - max(g0, b0) > 20) {
                            r = max(r, (r0 * 1.20f).toInt()).coerceIn(0, 255)
                            g = (g * 0.84f).toInt().coerceIn(0, 255)
                            b = (b * 0.84f).toInt().coerceIn(0, 255)
                        } else if (b0 - r0 > 18) {
                            b = max(b, (b0 * 1.16f).toInt()).coerceIn(0, 255)
                        }
                        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }

                    ScanFilterMode.SHARP_DOC -> {
                        // Crisp high-clarity scan: flattened illumination + S-curve contrast + edge sharpening
                        val sharpVal = sharpenedLuma[idx].toFloat()
                        val normRatio = (sharpVal / localPaperBg).coerceIn(0f, 1.35f)
                        val detailScale = if (luma[idx] > 4) (sharpVal / luma[idx]).coerceIn(0.65f, 1.45f) else 1f
                        val gain = (250f / localPaperBg).coerceIn(0.92f, 2.75f) * detailScale

                        val chroma = max(r0, max(g0, b0)) - min(r0, min(g0, b0))
                        if (chroma < 24 && normRatio > 0.84f) {
                            (0xFF shl 24) or (252 shl 16) or (252 shl 8) or 252
                        } else if (chroma < 26 && normRatio < 0.74f) {
                            val ink = ((normRatio / 0.74f) * 76f).toInt().coerceIn(10, 88)
                            (0xFF shl 24) or (ink shl 16) or (ink shl 8) or ink
                        } else {
                            val r = (r0 * gain).toInt().coerceIn(0, 255)
                            val g = (g0 * gain).toInt().coerceIn(0, 255)
                            val b = (b0 * gain).toInt().coerceIn(0, 255)
                            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                    }

                    ScanFilterMode.GRAYSCALE -> {
                        val ratio = (luma[idx] / localPaperBg).coerceIn(0f, 1.25f)
                        val gray = when {
                            ratio >= 0.90f -> 248
                            ratio <= 0.20f -> 18
                            else -> (((ratio - 0.20f) / 0.70f) * 230f + 18f).toInt().coerceIn(18, 248)
                        }
                        (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
                    }

                    ScanFilterMode.BLACK_WHITE -> {
                        val ratio = luma[idx] / localPaperBg
                        val bw = when {
                            ratio < 0.78f -> 16
                            ratio > 0.89f -> 254
                            else -> (16f + ((ratio - 0.78f) / 0.11f) * 238f).toInt().coerceIn(16, 254)
                        }
                        (0xFF shl 24) or (bw shl 16) or (bw shl 8) or bw
                    }
                }
            }
        }
        return out
    }

    private class CoarseGrid(val width: Int, val height: Int, val values: FloatArray)

    private fun estimatePaperBackgroundGrid(luma: IntArray, w: Int, h: Int): CoarseGrid {
        val step = max(4, min(w, h) / 64).coerceAtMost(12)
        val gw = max(4, (w + step - 1) / step)
        val gh = max(4, (h + step - 1) / step)
        val base = FloatArray(gw * gh)

        // Pick bright percentile representative per block so text strokes inside a block never pull background down
        for (gy in 0 until gh) {
            val yStart = min(h - 1, gy * step)
            val yEnd = min(h, yStart + step)
            for (gx in 0 until gw) {
                val xStart = min(w - 1, gx * step)
                val xEnd = min(w, xStart + step)
                var maxVal = 0
                var sumTop = 0
                var count = 0
                for (yy in yStart until yEnd step 2) {
                    val rOff = yy * w
                    for (xx in xStart until xEnd step 2) {
                        val v = luma[rOff + xx]
                        if (v > maxVal) maxVal = v
                        sumTop += v
                        count++
                    }
                }
                val mean = if (count > 0) sumTop.toFloat() / count else maxVal.toFloat()
                base[gy * gw + gx] = maxVal * 0.72f + mean * 0.28f
            }
        }

        // 2 passes of 3x3 morphological max dilation followed by 2 smoothing passes for shadow envelopes
        var dilated = base
        repeat(2) {
            val next = FloatArray(gw * gh)
            for (gy in 0 until gh) {
                for (gx in 0 until gw) {
                    var best = dilated[gy * gw + gx]
                    for (dy in -1..1) {
                        val yy = (gy + dy).coerceIn(0, gh - 1)
                        val rOff = yy * gw
                        for (dx in -1..1) {
                            val xx = (gx + dx).coerceIn(0, gw - 1)
                            if (dilated[rOff + xx] > best) best = dilated[rOff + xx]
                        }
                    }
                    next[gy * gw + gx] = best
                }
            }
            dilated = next
        }

        repeat(2) {
            val smoothed = FloatArray(gw * gh)
            for (gy in 0 until gh) {
                for (gx in 0 until gw) {
                    var sum = 0f
                    var cnt = 0
                    for (dy in -1..1) {
                        val yy = (gy + dy).coerceIn(0, gh - 1)
                        val rOff = yy * gw
                        for (dx in -1..1) {
                            val xx = (gx + dx).coerceIn(0, gw - 1)
                            sum += dilated[rOff + xx]
                            cnt++
                        }
                    }
                    smoothed[gy * gw + gx] = sum / cnt
                }
            }
            dilated = smoothed
        }
        return CoarseGrid(gw, gh, dilated)
    }

    private fun computeUnsharpLuma(luma: IntArray, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val ym = max(0, y - 1) * w
            val y0 = y * w
            val yp = min(h - 1, y + 1) * w
            for (x in 0 until w) {
                val xm = max(0, x - 1)
                val xp = min(w - 1, x + 1)
                val blur = (luma[ym + xm] + luma[ym + x] + luma[ym + xp] +
                    luma[y0 + xm] + luma[y0 + x] + luma[y0 + xp] +
                    luma[yp + xm] + luma[yp + x] + luma[yp + xp]) / 9f
                val center = luma[y0 + x]
                out[y0 + x] = (center + (center - blur) * 0.72f).roundToInt().coerceIn(0, 255)
            }
        }
        return out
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
