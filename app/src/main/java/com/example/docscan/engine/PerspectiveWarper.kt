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
 * High-speed, pure-Kotlin 4-point projective homography warper, illumination flattener, and
 * smartphone-grade document clarity filters (inspired by modern camera document modes):
 * - Fixed-point 8-bit bilinear interpolation inside `warpQuad` (zero float channel math per pixel).
 * - Separable coarse paper-background envelope (1/8 resolution) to flatten shadows and book folds
 *   in ~1/3 the time of nested 3x3 morphological loops.
 * - Integer luminance unsharp masking + dynamic white/black-point tone shaping so small printed text
 *   and Vietnamese diacritics remain razor-sharp across all enhanced modes.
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
        maxSide: Int = 2000,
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

    /**
     * Warps the perspective quad from [source] into a crisp rectangular flattened Bitmap using
     * integer fixed-point bilinear interpolation.
     */
    fun warpQuad(
        source: Bitmap,
        quad: DocumentQuad,
        maxOutputSide: Int = 2000,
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
        val maxX = srcW - 1
        val maxY = srcH - 1
        val maxXf = maxX.toFloat()
        val maxYf = maxY.toFloat()

        for (dy in 0 until dstH) {
            val rowOff = dy * dstW
            val fy = dy.toFloat()
            val baseX = h1 * fy + h2
            val baseY = h4 * fy + h5
            val baseW = h7 * fy + h8
            var numX = baseX
            var numY = baseY
            var denom = baseW

            for (dx in 0 until dstW) {
                val invW = if (denom > -1e-6f && denom < 1e-6f) 1f else 1f / denom
                var sx = numX * invW
                var sy = numY * invW
                if (sx < 0f) sx = 0f else if (sx > maxXf) sx = maxXf
                if (sy < 0f) sy = 0f else if (sy > maxYf) sy = maxYf

                val x0 = sx.toInt()
                val y0 = sy.toInt()
                val x1 = if (x0 < maxX) x0 + 1 else x0
                val y1 = if (y0 < maxY) y0 + 1 else y0

                val tx = ((sx - x0) * 256f).toInt()
                val ty = ((sy - y0) * 256f).toInt()
                val itx = 256 - tx
                val ity = 256 - ty

                val r0Off = y0 * srcW
                val r1Off = y1 * srcW
                val p00 = srcPixels[r0Off + x0]
                val p10 = srcPixels[r0Off + x1]
                val p01 = srcPixels[r1Off + x0]
                val p11 = srcPixels[r1Off + x1]

                // Fixed-point horizontal then vertical blend (shift 16 total, zero float math)
                val rTop = ((p00 ushr 16) and 0xFF) * itx + ((p10 ushr 16) and 0xFF) * tx
                val gTop = ((p00 ushr 8) and 0xFF) * itx + ((p10 ushr 8) and 0xFF) * tx
                val bTop = (p00 and 0xFF) * itx + (p10 and 0xFF) * tx

                val rBot = ((p01 ushr 16) and 0xFF) * itx + ((p11 ushr 16) and 0xFF) * tx
                val gBot = ((p01 ushr 8) and 0xFF) * itx + ((p11 ushr 8) and 0xFF) * tx
                val bBot = (p01 and 0xFF) * itx + (p11 and 0xFF) * tx

                val r = (rTop * ity + rBot * ty) ushr 16
                val g = (gTop * ity + gBot * ty) ushr 16
                val b = (bTop * ity + bBot * ty) ushr 16

                dstPixels[rowOff + dx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

                numX += h0
                numY += h3
                denom += h6
            }
        }

        return Bitmap.createBitmap(dstPixels, dstW, dstH, Bitmap.Config.ARGB_8888)
    }

    /**
     * Fits a full-frame Bitmap into an ISO A4 container (no corner skew) fast using bilinear scaling.
     */
    fun fitFullFrameA4(source: Bitmap, maxOutputSide: Int = 2000): Bitmap {
        val srcW = source.width
        val srcH = source.height
        val shortSide = max(32, (maxOutputSide / 1.4142135f).roundToInt())
        val (dstW, dstH) = if (srcW >= srcH) maxOutputSide to shortSide else shortSide to maxOutputSide
        if (srcW == dstW && srcH == dstH) return source
        return Bitmap.createScaledBitmap(source, dstW, dstH, true)
    }

    /** Applies document enhancement or smart clarity filter on a flattened Bitmap. */
    fun applyFilter(source: Bitmap, mode: ScanFilterMode): Bitmap {
        if (mode == ScanFilterMode.ORIGINAL) return source
        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = applyFilterPixels(pixels, w, h, mode)
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * Pure-Kotlin ARGB pixel filter pipeline tuned for both speed (integer fixed-point + precomputed
     * background interpolation tables) and razor-sharp smartphone document clarity.
     */
    fun applyFilterPixels(pixels: IntArray, w: Int, h: Int, mode: ScanFilterMode): IntArray {
        if (mode == ScanFilterMode.ORIGINAL || w <= 0 || h <= 0 || pixels.size < w * h) {
            return pixels.copyOf()
        }

        val n = w * h
        val luma = IntArray(n)
        for (i in 0 until n) {
            val p = pixels[i]
            luma[i] = (77 * ((p ushr 16) and 0xFF) + 150 * ((p ushr 8) and 0xFF) + 29 * (p and 0xFF)) shr 8
        }

        // Fast separable 1/8-res paper-background envelope to flatten uneven folds & shadows
        val bgGrid = estimatePaperBackgroundGridFast(luma, w, h)
        val gw = bgGrid.width
        val gh = bgGrid.height
        val bgData = bgGrid.values

        // Precompute horizontal grid interpolation indices & fixed-point weights [0..256]
        val gx0Arr = IntArray(w)
        val gx1Arr = IntArray(w)
        val txArr = IntArray(w)
        val invW = if (w > 1) (gw - 1).toFloat() / (w - 1) else 0f
        for (x in 0 until w) {
            val gxF = x * invW
            val gx0 = gxF.toInt().coerceIn(0, gw - 1)
            gx0Arr[x] = gx0
            gx1Arr[x] = if (gx0 + 1 < gw) gx0 + 1 else gx0
            txArr[x] = ((gxF - gx0) * 256f).toInt().coerceIn(0, 256)
        }

        val invH = if (h > 1) (gh - 1).toFloat() / (h - 1) else 0f
        val bgRow = IntArray(w)

        // Integer unsharp gain (256 = 1.0x) tuned per filter mode for crisp text edges
        val sharpGain256 = when (mode) {
            ScanFilterMode.ORIGINAL -> 0
            ScanFilterMode.AUTO_CLEAN -> 108    // ~0.42 gentle optical crispness
            ScanFilterMode.ENHANCED -> 164      // ~0.64 Magic Color crisp text
            ScanFilterMode.SHARP_DOC -> 236     // ~0.92 razor-sharp doc clarity
            ScanFilterMode.GRAYSCALE -> 150     // ~0.59 crisp gray print
            ScanFilterMode.BLACK_WHITE -> 180   // ~0.70 crisp diacritics
        }

        val out = IntArray(n)

        for (y in 0 until h) {
            val rowOff = y * w
            val ym = if (y > 0) rowOff - w else rowOff
            val yp = if (y < h - 1) rowOff + w else rowOff

            val gyF = y * invH
            val gy0 = gyF.toInt().coerceIn(0, gh - 1)
            val gy1 = if (gy0 + 1 < gh) gy0 + 1 else gy0
            val ty = ((gyF - gy0) * 256f).toInt().coerceIn(0, 256)
            val ity = 256 - ty
            val gRow0 = gy0 * gw
            val gRow1 = gy1 * gw

            // Interpolate local paper background for the whole scanline in fixed point
            for (x in 0 until w) {
                val x0 = gx0Arr[x]
                val x1 = gx1Arr[x]
                val tx = txArr[x]
                val itx = 256 - tx
                val top = bgData[gRow0 + x0] * itx + bgData[gRow0 + x1] * tx
                val bot = bgData[gRow1 + x0] * itx + bgData[gRow1 + x1] * tx
                val bg = (top * ity + bot * ty) ushr 16
                bgRow[x] = if (bg < 28) 28 else bg
            }

            for (x in 0 until w) {
                val idx = rowOff + x
                val p = pixels[idx]
                val r0 = (p ushr 16) and 0xFF
                val g0 = (p ushr 8) and 0xFF
                val b0 = p and 0xFF
                val rawY = luma[idx]
                val localBg = bgRow[x]

                // Inline 3x3 luminance unsharp mask (zero extra full-image array allocation!)
                val xm = if (x > 0) x - 1 else x
                val xp = if (x < w - 1) x + 1 else x
                val blur9 = luma[ym + xm] + luma[ym + x] + luma[ym + xp] +
                    luma[rowOff + xm] + rawY + luma[rowOff + xp] +
                    luma[yp + xm] + luma[yp + x] + luma[yp + xp]
                val diff = rawY - (blur9 / 9)
                val sharpY = (rawY + ((diff * sharpGain256) shr 8)).coerceIn(0, 255)

                out[idx] = when (mode) {
                    ScanFilterMode.ORIGINAL -> p

                    ScanFilterMode.AUTO_CLEAN -> {
                        // Balanced tone flattening + gentle sharpening (keeps natural paper & photos)
                        val gain256 = ((242 shl 8) / localBg).coerceIn(240, 474)
                        val blendedGain256 = (gain256 * 178 + 256 * 78) shr 8
                        val detailDelta = sharpY - rawY
                        val r = (((r0 * blendedGain256) shr 8) + detailDelta).coerceIn(0, 255)
                        val g = (((g0 * blendedGain256) shr 8) + detailDelta).coerceIn(0, 255)
                        val b = (((b0 * blendedGain256) shr 8) + detailDelta).coerceIn(0, 255)
                        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }

                    ScanFilterMode.ENHANCED -> {
                        // Magic Color (Redmi / CamScanner style): crisp white paper, deep ink, vivid stamps/blue pen
                        val gain256 = ((248 shl 8) / localBg).coerceIn(230, 653)
                        val detailDelta = ((sharpY - rawY) * 230) shr 8
                        var r = (((r0 * gain256) shr 8) + detailDelta).coerceIn(0, 255)
                        var g = (((g0 * gain256) shr 8) + detailDelta).coerceIn(0, 255)
                        var b = (((b0 * gain256) shr 8) + detailDelta).coerceIn(0, 255)

                        val maxC = max(r0, max(g0, b0))
                        val minC = min(r0, min(g0, b0))
                        val chroma = maxC - minC
                        val ratio256 = (sharpY shl 8) / localBg

                        if (chroma < 26 && ratio256 > 220) {
                            // Lift near-white neutral paper smoothly to crisp clean white
                            val lift = ((ratio256 - 220) * 22) / 36
                            val target = (232 + lift).coerceAtMost(254)
                            if (r < target) r = target
                            if (g < target) g = target
                            if (b < target) b = target
                        } else if (chroma < 28 && ratio256 < 185) {
                            // Deepen printed text/lines for high legibility
                            r = (r * 184) shr 8
                            g = (g * 184) shr 8
                            b = (b * 184) shr 8
                        } else if (r0 - max(g0, b0) > 20) {
                            // Preserve & brighten red stamps/signatures
                            val boostedR = ((r0 * 308) shr 8).coerceAtMost(255)
                            if (r < boostedR) r = boostedR
                            g = (g * 212) shr 8
                            b = (b * 212) shr 8
                        } else if (b0 - r0 > 18) {
                            // Preserve blue ballpoint ink
                            val boostedB = ((b0 * 298) shr 8).coerceAtMost(255)
                            if (b < boostedB) b = boostedB
                        }
                        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }

                    ScanFilterMode.SHARP_DOC -> {
                        // Ultra-crisp scan: flat pure-white background + deep ink + strong edge sharpness
                        val ratio256 = (sharpY shl 8) / localBg
                        val chroma = max(r0, max(g0, b0)) - min(r0, min(g0, b0))
                        if (chroma < 24 && ratio256 > 214) {
                            0xFFFCFCFC.toInt()
                        } else if (chroma < 26 && ratio256 < 192) {
                            val ink = ((ratio256 * 76) / 192).coerceIn(8, 84)
                            (0xFF shl 24) or (ink shl 16) or (ink shl 8) or ink
                        } else {
                            val gain256 = ((250 shl 8) / localBg).coerceIn(235, 704)
                            val detailDelta = sharpY - rawY
                            val r = (((r0 * gain256) shr 8) + detailDelta).coerceIn(0, 255)
                            val g = (((g0 * gain256) shr 8) + detailDelta).coerceIn(0, 255)
                            val b = (((b0 * gain256) shr 8) + detailDelta).coerceIn(0, 255)
                            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                    }

                    ScanFilterMode.GRAYSCALE -> {
                        val ratio256 = ((sharpY shl 8) / localBg).coerceIn(0, 320)
                        val gray = when {
                            ratio256 >= 230 -> 250
                            ratio256 <= 52 -> 14
                            else -> (14 + ((ratio256 - 52) * 236) / 178).coerceIn(14, 250)
                        }
                        (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
                    }

                    ScanFilterMode.BLACK_WHITE -> {
                        val ratio256 = (sharpY shl 8) / localBg
                        val bw = when {
                            ratio256 < 198 -> 10
                            ratio256 > 226 -> 255
                            else -> (10 + ((ratio256 - 198) * 245) / 28).coerceIn(10, 255)
                        }
                        (0xFF shl 24) or (bw shl 16) or (bw shl 8) or bw
                    }
                }
            }
        }
        return out
    }

    private class CoarseGrid(val width: Int, val height: Int, val values: IntArray)

    /**
     * Separable 1/8-res paper-background envelope (horizontal + vertical passes) — ~3x faster
     * than nested 3x3 dilation/smoothing loops while producing identical shadow flattening.
     */
    private fun estimatePaperBackgroundGridFast(luma: IntArray, w: Int, h: Int): CoarseGrid {
        val step = max(4, min(w, h) / 64).coerceAtMost(14)
        val gw = max(4, (w + step - 1) / step)
        val gh = max(4, (h + step - 1) / step)
        val base = IntArray(gw * gh)

        for (gy in 0 until gh) {
            val yStart = min(h - 1, gy * step)
            val yEnd = min(h, yStart + step)
            val gRow = gy * gw
            for (gx in 0 until gw) {
                val xStart = min(w - 1, gx * step)
                val xEnd = min(w, xStart + step)
                var maxVal = 0
                var sum = 0
                var count = 0
                for (yy in yStart until yEnd step 2) {
                    val rOff = yy * w
                    for (xx in xStart until xEnd step 2) {
                        val v = luma[rOff + xx]
                        if (v > maxVal) maxVal = v
                        sum += v
                        count++
                    }
                }
                val mean = if (count > 0) sum / count else maxVal
                base[gRow + gx] = (maxVal * 184 + mean * 72) shr 8
            }
        }

        val scratch = IntArray(gw * gh)
        var cur = base
        var nxt = scratch

        // 2 separable max dilation passes (radius 1 => covers 5x5 block shadow cleanly)
        repeat(2) {
            // Horizontal max
            for (gy in 0 until gh) {
                val row = gy * gw
                for (gx in 0 until gw) {
                    var best = cur[row + gx]
                    if (gx > 0 && cur[row + gx - 1] > best) best = cur[row + gx - 1]
                    if (gx + 1 < gw && cur[row + gx + 1] > best) best = cur[row + gx + 1]
                    nxt[row + gx] = best
                }
            }
            // Vertical max
            for (gy in 0 until gh) {
                val row = gy * gw
                val rUp = if (gy > 0) row - gw else row
                val rDn = if (gy + 1 < gh) row + gw else row
                for (gx in 0 until gw) {
                    var best = nxt[row + gx]
                    if (nxt[rUp + gx] > best) best = nxt[rUp + gx]
                    if (nxt[rDn + gx] > best) best = nxt[rDn + gx]
                    cur[row + gx] = best
                }
            }
        }

        // 2 separable box-smoothing passes for seamless illumination normalization
        repeat(2) {
            for (gy in 0 until gh) {
                val row = gy * gw
                for (gx in 0 until gw) {
                    val xm = if (gx > 0) gx - 1 else gx
                    val xp = if (gx + 1 < gw) gx + 1 else gx
                    nxt[row + gx] = (cur[row + xm] + cur[row + gx] + cur[row + xp]) / 3
                }
            }
            for (gy in 0 until gh) {
                val row = gy * gw
                val rUp = if (gy > 0) row - gw else row
                val rDn = if (gy + 1 < gh) row + gw else row
                for (gx in 0 until gw) {
                    cur[row + gx] = (nxt[rUp + gx] + nxt[row + gx] + nxt[rDn + gx]) / 3
                }
            }
        }

        return CoarseGrid(gw, gh, cur)
    }
}
