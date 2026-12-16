package com.example.docscan.engine

import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.PointF2
import com.example.docscan.model.SideScores
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin document detector operating on Y (and optional U/V chroma) planes of YUV_420_888 frames.
 *
 * Key capabilities:
 * - Multi-channel luma + chroma Sobel gradient & border-contrast fusion (handles low-luma-contrast
 *   cream/colored documents on warm wood or tinted desks).
 * - Multi-strategy quad proposal:
 *   1. Connected edge components -> convex hull -> 4-corner reduction.
 *   2. Step-filtered orientation projection pairing (ignores interior book spines/printed borders).
 *   3. Quadrant half-plane perspective line fitting (handles steep camera keystone tilt).
 *   4. Multi-seed center-outward ray casting (handles glare/occlusion/broken boundaries).
 * - Polarity- and step-aware RANSAC + sub-pixel Sobel snapping (prevents snapping onto inner printed tables).
 * - Core-texture & periodic-grid rejection (rejects keyboards/tile grids without rejecting framed documents).
 */
class DocumentDetector(
    private val maxSide: Int = 384,
    private val minConfidence: Float = 0.44f
) {
    data class Result(
        val quad: DocumentQuad,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val quality: Float
    )

    private data class Line2D(val a: Float, val b: Float, val c: Float)

    private data class Pt(val x: Float, val y: Float, val w: Float)

    private data class ProjPeak(val bin: Int, val d: Float, val score: Float, val stepSign: Float)

    /** Reusable primitive arrays allocated only when working dimensions change. */
    private class Workspace(val w: Int, val h: Int) {
        val n = w * h
        val gray = IntArray(n)
        val smooth = IntArray(n)
        val uRaw = IntArray(n)
        val vRaw = IntArray(n)
        val uSmooth = IntArray(n)
        val vSmooth = IntArray(n)
        var hasChroma = false

        val gx = FloatArray(n)
        val gy = FloatArray(n)
        val mag = FloatArray(n)
        val nms = FloatArray(n)
        val edgeState = ByteArray(n) // 0 = none, 1 = weak, 2 = strong
        val visited = BooleanArray(n)
        val queue = IntArray(n)
        val compX = IntArray(n)
        val compY = IntArray(n)
        val hullIdx = IntArray(n)
        val order = IntArray(n)
        val hist = IntArray(256)
        val angleHist = FloatArray(36)
    }

    private var workspace: Workspace? = null

    private fun obtainWorkspace(w: Int, h: Int): Workspace {
        val current = workspace
        if (current != null && current.w == w && current.h == h) {
            return current
        }
        return Workspace(w, h).also { workspace = it }
    }

    fun detect(
        y: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int = 1,
        previousQuad: DocumentQuad? = null,
        u: ByteArray? = null,
        v: ByteArray? = null,
        uvRowStride: Int = 0,
        uvPixelStride: Int = 1
    ): Result? {
        if (width < 32 || height < 32 || y.isEmpty()) return null
        val requiredLast = (height - 1) * rowStride + (width - 1) * pixelStride
        if (requiredLast >= y.size || rowStride < width * pixelStride) return null

        val scale = min(1f, maxSide.toFloat() / max(width, height))
        val w = max(32, (width * scale).roundToInt())
        val h = max(32, (height * scale).roundToInt())
        val ws = obtainWorkspace(w, h)

        val uvW = (width + 1) / 2
        val uvH = (height + 1) / 2
        val validChroma = u != null && v != null && uvRowStride >= uvW * uvPixelStride &&
            ((uvH - 1) * uvRowStride + (uvW - 1) * uvPixelStride) < min(u.size, v.size)
        ws.hasChroma = validChroma

        downsampleBox(y, width, height, rowStride, pixelStride, ws, scale)
        gaussianSmooth3x3(ws.gray, ws.smooth, w, h)
        if (validChroma) {
            downsampleChroma(u, v, width, height, uvRowStride, uvPixelStride, ws, scale)
            gaussianSmooth3x3(ws.uRaw, ws.uSmooth, w, h)
            gaussianSmooth3x3(ws.vRaw, ws.vSmooth, w, h)
        }

        computeSobelAndNms(ws)
        val (globalLow, globalHigh) = buildAdaptiveEdges(ws)

        val candidates = ArrayList<DocumentQuad>(16)
        val prevSmall = previousQuad?.let { pq ->
            DocumentQuad(
                PointF2(pq.tl.x * scale, pq.tl.y * scale),
                PointF2(pq.tr.x * scale, pq.tr.y * scale),
                PointF2(pq.br.x * scale, pq.br.y * scale),
                PointF2(pq.bl.x * scale, pq.bl.y * scale),
                pq.confidence
            ).normalizedOrder().takeIf { it.isValid(w, h) }
        }
        if (prevSmall != null) {
            candidates.add(prevSmall)
        }

        // Strategy A: Connected components + rotation-invariant 4-vertex hull simplification.
        collectComponentCandidates(ws, candidates)

        // Strategy B: Step-filtered orientation clustering (global + center-weighted for overlapping sheets).
        collectOrientationCandidates(ws, globalLow, candidates)

        // Strategy C: Perspective quadrant line fitting when component/orientation yield few candidates.
        if (candidates.size < 6) {
            collectPerspectiveQuadrantCandidates(ws, globalLow, candidates)
        }

        // Strategy D: Center-outward ray casting (always runs to isolate topmost centered sheet over clutter).
        collectCenterRayCandidates(ws, globalLow, candidates)

        if (candidates.isEmpty()) return null

        var bestQuad: DocumentQuad? = null
        var bestScore = 0f
        val frameArea = (w * h).toFloat()
        val deduped = deduplicateProposals(candidates, min(w, h) * 0.02f)
            .sortedByDescending { cand ->
                val ratio = cand.area() / frameArea
                val fillWeight = when {
                    ratio > 0.85f -> 0.35f
                    ratio in 0.18f..0.72f -> 0.55f + (1f - abs(ratio - 0.42f) / 0.35f) * 0.25f
                    else -> ratio.coerceAtMost(0.75f)
                }
                val centerBias = computeCenterPriority(cand, w, h) * 0.26f
                val trackBoost = if (prevSmall != null && cand.maxCornerDistance(prevSmall) < min(w, h) * 0.14f) 0.35f else 0f
                fillWeight + centerBias + trackBoost
            }
            .take(24)

        for (proposal in deduped) {
            val ransacQuad = fitQuadByRansacSides(proposal, ws, globalLow) ?: proposal
            val snappedQuad = snapQuadToSobelEdges(ransacQuad, ws, globalLow)
            val normalized = snappedQuad.normalizedOrder()
            if (!normalized.isValid(w, h)) continue

            val scored = scoreQuadCandidate(normalized, ws, globalLow, globalHigh, prevSmall) ?: continue
            if (scored.confidence > bestScore) {
                bestScore = scored.confidence
                bestQuad = scored
            }
        }

        val winner = bestQuad ?: return null
        if (bestScore < minConfidence) return null

        val invScale = 1f / scale
        val fullQuad = DocumentQuad(
            tl = PointF2(winner.tl.x * invScale, winner.tl.y * invScale),
            tr = PointF2(winner.tr.x * invScale, winner.tr.y * invScale),
            br = PointF2(winner.br.x * invScale, winner.br.y * invScale),
            bl = PointF2(winner.bl.x * invScale, winner.bl.y * invScale),
            confidence = bestScore.coerceIn(0f, 1f),
            sideScores = winner.sideScores
        )
        return Result(fullQuad, width, height, bestScore)
    }

    private fun downsampleBox(
        y: ByteArray,
        srcW: Int,
        srcH: Int,
        rowStride: Int,
        pixelStride: Int,
        ws: Workspace,
        scale: Float
    ) {
        val w = ws.w
        val h = ws.h
        val step = (1f / scale).coerceAtLeast(1f)
        val halfBox = max(0, ((step - 1f) * 0.5f).toInt().coerceAtMost(1))
        val gray = ws.gray

        for (dy in 0 until h) {
            val syCenter = min(srcH - 1, ((dy + 0.5f) / scale).toInt())
            val y0 = max(0, syCenter - halfBox)
            val y1 = min(srcH - 1, syCenter + halfBox)
            val rowOut = dy * w
            for (dx in 0 until w) {
                val sxCenter = min(srcW - 1, ((dx + 0.5f) / scale).toInt())
                val x0 = max(0, sxCenter - halfBox)
                val x1 = min(srcW - 1, sxCenter + halfBox)
                var sum = 0
                var count = 0
                for (sy in y0..y1) {
                    val rowBase = sy * rowStride
                    for (sx in x0..x1) {
                        sum += y[rowBase + sx * pixelStride].toInt() and 0xff
                        count++
                    }
                }
                gray[rowOut + dx] = sum / count
            }
        }
    }

    private fun downsampleChroma(
        u: ByteArray,
        v: ByteArray,
        srcW: Int,
        srcH: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        ws: Workspace,
        scale: Float
    ) {
        val w = ws.w
        val h = ws.h
        val uvW = (srcW + 1) / 2
        val uvH = (srcH + 1) / 2
        val uRaw = ws.uRaw
        val vRaw = ws.vRaw

        for (dy in 0 until h) {
            val sy = min(srcH - 1, ((dy + 0.5f) / scale).toInt())
            val cy = min(uvH - 1, sy ushr 1)
            val rowBase = cy * uvRowStride
            val rowOut = dy * w
            for (dx in 0 until w) {
                val sx = min(srcW - 1, ((dx + 0.5f) / scale).toInt())
                val cx = min(uvW - 1, sx ushr 1)
                val off = rowBase + cx * uvPixelStride
                uRaw[rowOut + dx] = u[off].toInt() and 0xff
                vRaw[rowOut + dx] = v[off].toInt() and 0xff
            }
        }
    }

    private fun gaussianSmooth3x3(src: IntArray, dst: IntArray, w: Int, h: Int) {
        for (x in 0 until w) {
            dst[x] = src[x]
            dst[(h - 1) * w + x] = src[(h - 1) * w + x]
        }
        for (y in 1 until h - 1) {
            val row = y * w
            dst[row] = src[row]
            dst[row + w - 1] = src[row + w - 1]
            for (x in 1 until w - 1) {
                val i = row + x
                val sum = src[i - w - 1] + (src[i - w] shl 1) + src[i - w + 1] +
                    (src[i - 1] shl 1) + (src[i] shl 2) + (src[i + 1] shl 1) +
                    src[i + w - 1] + (src[i + w] shl 1) + src[i + w + 1]
                dst[i] = sum shr 4
            }
        }
    }

    /** Computes multi-channel (Y + scaled U/V) Sobel gradient and 4-direction NMS. */
    private fun computeSobelAndNms(ws: Workspace) {
        val w = ws.w
        val h = ws.h
        val g = ws.smooth
        val uS = ws.uSmooth
        val vS = ws.vSmooth
        val hasChroma = ws.hasChroma
        val gxArr = ws.gx
        val gyArr = ws.gy
        val magArr = ws.mag
        val nmsArr = ws.nms

        java.util.Arrays.fill(magArr, 0f)
        java.util.Arrays.fill(nmsArr, 0f)
        java.util.Arrays.fill(gxArr, 0f)
        java.util.Arrays.fill(gyArr, 0f)

        val chromaGain = 1.45f
        val chromaGainSq = chromaGain * chromaGain

        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val i = row + x
                val gxY = (-g[i - w - 1] + g[i - w + 1] - 2 * g[i - 1] + 2 * g[i + 1] - g[i + w - 1] + g[i + w + 1]).toFloat()
                val gyY = (-g[i - w - 1] - 2 * g[i - w] - g[i - w + 1] + g[i + w - 1] + 2 * g[i + w] + g[i + w + 1]).toFloat()
                val magY2 = gxY * gxY + gyY * gyY

                if (!hasChroma) {
                    gxArr[i] = gxY
                    gyArr[i] = gyY
                    magArr[i] = sqrt(magY2)
                } else {
                    val gxU = (-uS[i - w - 1] + uS[i - w + 1] - 2 * uS[i - 1] + 2 * uS[i + 1] - uS[i + w - 1] + uS[i + w + 1]).toFloat()
                    val gyU = (-uS[i - w - 1] - 2 * uS[i - w] - uS[i - w + 1] + uS[i + w - 1] + 2 * uS[i + w] + uS[i + w + 1]).toFloat()
                    val gxV = (-vS[i - w - 1] + vS[i - w + 1] - 2 * vS[i - 1] + 2 * vS[i + 1] - vS[i + w - 1] + vS[i + w + 1]).toFloat()
                    val gyV = (-vS[i - w - 1] - 2 * vS[i - w] - vS[i - w + 1] + vS[i + w - 1] + 2 * vS[i + w] + vS[i + w + 1]).toFloat()

                    val magU2 = (gxU * gxU + gyU * gyU) * chromaGainSq
                    val magV2 = (gxV * gxV + gyV * gyV) * chromaGainSq
                    val magTotal = sqrt(magY2 + magU2 + magV2)
                    magArr[i] = magTotal

                    if (magTotal > 1e-3f) {
                        // Use direction of the strongest channel scaled to total magnitude.
                        val dirX: Float
                        val dirY: Float
                        val dirMag: Float
                        if (magY2 >= magU2 && magY2 >= magV2) {
                            dirX = gxY; dirY = gyY; dirMag = sqrt(magY2)
                        } else if (magU2 >= magV2) {
                            dirX = gxU; dirY = gyU; dirMag = sqrt(gxU * gxU + gyU * gyU)
                        } else {
                            dirX = gxV; dirY = gyV; dirMag = sqrt(gxV * gxV + gyV * gyV)
                        }
                        val ratio = if (dirMag > 1e-4f) magTotal / dirMag else 0f
                        gxArr[i] = dirX * ratio
                        gyArr[i] = dirY * ratio
                    }
                }
            }
        }

        // 4-direction NMS without atan2: compare |gx| vs |gy| with tan(22.5°) ≈ 5/12
        for (y in 2 until h - 2) {
            val row = y * w
            for (x in 2 until w - 2) {
                val i = row + x
                val m = magArr[i]
                if (m <= 10f) continue
                val gxi = gxArr[i]
                val gyi = gyArr[i]
                val ax = abs(gxi)
                val ay = abs(gyi)
                val isMax = if (ax * 5f >= ay * 12f) {
                    m >= magArr[i - 1] && m >= magArr[i + 1]
                } else if (ay * 5f >= ax * 12f) {
                    m >= magArr[i - w] && m >= magArr[i + w]
                } else if (gxi * gyi >= 0f) {
                    m >= magArr[i - w - 1] && m >= magArr[i + w + 1]
                } else {
                    m >= magArr[i - w + 1] && m >= magArr[i + w - 1]
                }
                if (isMax) nmsArr[i] = m
            }
        }
    }

    private fun buildAdaptiveEdges(ws: Workspace): Pair<Float, Float> {
        val w = ws.w
        val h = ws.h
        val nms = ws.nms
        val hist = ws.hist
        java.util.Arrays.fill(hist, 0)

        var nonZero = 0
        for (i in 0 until ws.n) {
            val v = nms[i]
            if (v > 10f) {
                val bin = (v * 0.25f).toInt().coerceIn(0, 255)
                hist[bin]++
                nonZero++
            }
        }

        val globalHigh = if (nonZero < 16) {
            34f
        } else {
            // Use 64th percentile so heavy printed text/inner boxes don't starve softer outer edges.
            val target = (nonZero * 0.64f).toInt()
            var acc = 0
            var binIdx = 255
            for (b in 0..255) {
                acc += hist[b]
                if (acc >= target) {
                    binIdx = b
                    break
                }
            }
            (binIdx * 4f).coerceIn(26f, 110f)
        }
        val globalLow = (globalHigh * 0.45f).coerceAtLeast(13f)

        val tilesX = 4
        val tilesY = 4
        val tileW = max(1, (w + tilesX - 1) / tilesX)
        val tileH = max(1, (h + tilesY - 1) / tilesY)
        val edgeState = ws.edgeState
        java.util.Arrays.fill(edgeState, 0.toByte())

        for (ty in 0 until tilesY) {
            val yStart = max(2, ty * tileH)
            val yEnd = min(h - 2, (ty + 1) * tileH)
            for (tx in 0 until tilesX) {
                val xStart = max(2, tx * tileW)
                val xEnd = min(w - 2, (tx + 1) * tileW)
                var tileSum = 0f
                var tileCount = 0
                for (y in yStart until yEnd) {
                    val row = y * w
                    for (x in xStart until xEnd) {
                        val v = nms[row + x]
                        if (v > 10f) {
                            tileSum += v
                            tileCount++
                        }
                    }
                }
                val tileMean = if (tileCount > 6) tileSum / tileCount else globalHigh
                val localHigh = (0.62f * globalHigh + 0.38f * (tileMean * 1.10f)).coerceIn(22f, 115f)
                val localLow = (localHigh * 0.45f).coerceAtLeast(12f)

                for (y in yStart until yEnd) {
                    val row = y * w
                    for (x in xStart until xEnd) {
                        val idx = row + x
                        val v = nms[idx]
                        if (v >= localHigh) {
                            edgeState[idx] = 2
                        } else if (v >= localLow) {
                            edgeState[idx] = 1
                        }
                    }
                }
            }
        }

        val q = ws.queue
        var head = 0
        var tail = 0
        for (i in 0 until ws.n) {
            if (edgeState[i] == 2.toByte()) q[tail++] = i
        }
        while (head < tail) {
            val idx = q[head++]
            val x = idx % w
            val y = idx / w
            for (dy in -1..1) {
                val ny = y + dy
                if (ny !in 1 until h - 1) continue
                val nRow = ny * w
                for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx
                    if (nx !in 1 until w - 1) continue
                    val ni = nRow + nx
                    if (edgeState[ni] == 1.toByte()) {
                        edgeState[ni] = 2
                        q[tail++] = ni
                    }
                }
            }
        }

        return globalLow to globalHigh
    }

    /** Strategy A: Connected components on thinned edges + rotation-invariant 4-corner hull reduction. */
    private fun collectComponentCandidates(ws: Workspace, out: MutableList<DocumentQuad>) {
        val w = ws.w
        val h = ws.h
        val edgeState = ws.edgeState
        val visited = ws.visited
        val q = ws.queue
        val compX = ws.compX
        val compY = ws.compY
        java.util.Arrays.fill(visited, false)

        val minPoints = max(18, (w + h) / 4)
        val minSpanW = w * 0.14f
        val minSpanH = h * 0.14f

        for (start in 0 until ws.n) {
            if (edgeState[start] != 2.toByte() || visited[start]) continue
            var head = 0
            var tail = 0
            var compCount = 0
            var minX = w
            var maxX = 0
            var minY = h
            var maxY = 0

            visited[start] = true
            q[tail++] = start

            while (head < tail) {
                val i = q[head++]
                val x = i % w
                val y = i / w
                compX[compCount] = x
                compY[compCount] = y
                compCount++
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y

                for (dy in -2..2) {
                    val ny = y + dy
                    if (ny !in 1 until h - 1) continue
                    val nRow = ny * w
                    for (dx in -2..2) {
                        if (dx == 0 && dy == 0) continue
                        val nx = x + dx
                        if (nx !in 1 until w - 1) continue
                        val ni = nRow + nx
                        if (edgeState[ni] == 2.toByte() && !visited[ni]) {
                            visited[ni] = true
                            q[tail++] = ni
                        }
                    }
                }
            }

            if (compCount < minPoints) continue
            val boxW = maxX - minX
            val boxH = maxY - minY
            if (boxW < minSpanW || boxH < minSpanH) continue
            if (boxW * boxH < w * h * 0.035f) continue

            val hullSize = convexHullPrimitive(compX, compY, compCount, ws.hullIdx, ws.order)
            if (hullSize < 4) continue

            simplifyHullToQuad(compX, compY, ws.hullIdx, hullSize)?.let { quad ->
                val norm = quad.normalizedOrder()
                if (norm.isValid(w, h)) out.add(norm)
            }
        }
    }

    private fun convexHullPrimitive(
        xs: IntArray,
        ys: IntArray,
        count: Int,
        hullIdx: IntArray,
        order: IntArray
    ): Int {
        if (count <= 2) return count
        for (i in 0 until count) order[i] = i
        sortPointIndices(order, 0, count - 1, xs, ys)

        fun cross(o: Int, a: Int, b: Int): Long {
            return (xs[a] - xs[o]).toLong() * (ys[b] - ys[o]) -
                (ys[a] - ys[o]).toLong() * (xs[b] - xs[o])
        }

        var k = 0
        for (i in 0 until count) {
            val idx = order[i]
            while (k >= 2 && cross(hullIdx[k - 2], hullIdx[k - 1], idx) <= 0L) k--
            hullIdx[k++] = idx
        }
        val lowerLimit = k + 1
        for (i in count - 2 downTo 0) {
            val idx = order[i]
            while (k >= lowerLimit && cross(hullIdx[k - 2], hullIdx[k - 1], idx) <= 0L) k--
            hullIdx[k++] = idx
        }
        return (k - 1).coerceAtLeast(0)
    }

    private fun sortPointIndices(order: IntArray, lo: Int, hi: Int, xs: IntArray, ys: IntArray) {
        if (lo >= hi) return
        val pivot = order[(lo + hi) ushr 1]
        val px = xs[pivot]
        val py = ys[pivot]
        var i = lo
        var j = hi
        while (i <= j) {
            while (xs[order[i]] < px || (xs[order[i]] == px && ys[order[i]] < py)) i++
            while (xs[order[j]] > px || (xs[order[j]] == px && ys[order[j]] > py)) j--
            if (i <= j) {
                val tmp = order[i]
                order[i] = order[j]
                order[j] = tmp
                i++
                j--
            }
        }
        if (lo < j) sortPointIndices(order, lo, j, xs, ys)
        if (i < hi) sortPointIndices(order, i, hi, xs, ys)
    }

    private fun simplifyHullToQuad(
        xs: IntArray,
        ys: IntArray,
        hullIdx: IntArray,
        hullSize: Int
    ): DocumentQuad? {
        if (hullSize < 4) return null
        val polyX = FloatArray(hullSize) { xs[hullIdx[it]].toFloat() }
        val polyY = FloatArray(hullSize) { ys[hullIdx[it]].toFloat() }
        var n = hullSize

        while (n > 4) {
            var removeAt = 0
            var minTriArea = Float.POSITIVE_INFINITY
            for (i in 0 until n) {
                val prev = (i - 1 + n) % n
                val next = (i + 1) % n
                val area2 = abs(
                    (polyX[i] - polyX[prev]) * (polyY[next] - polyY[prev]) -
                        (polyY[i] - polyY[prev]) * (polyX[next] - polyX[prev])
                )
                if (area2 < minTriArea) {
                    minTriArea = area2
                    removeAt = i
                }
            }
            for (k in removeAt until n - 1) {
                polyX[k] = polyX[k + 1]
                polyY[k] = polyY[k + 1]
            }
            n--
        }

        return DocumentQuad(
            PointF2(polyX[0], polyY[0]),
            PointF2(polyX[1], polyY[1]),
            PointF2(polyX[2], polyY[2]),
            PointF2(polyX[3], polyY[3])
        )
    }

    /**
     * Strategy B: Step-contrast weighted orientation clustering.
     * Weights edge points by step contrast across ±4px normal so true paper-to-desk boundaries
     * beat interior book spines, ruled lines, and printed inner frames.
     */
    private fun collectOrientationCandidates(
        ws: Workspace,
        globalLow: Float,
        out: MutableList<DocumentQuad>
    ) {
        val w = ws.w
        val h = ws.h
        val angleHist = ws.angleHist
        val centerAngleHist = FloatArray(36)
        java.util.Arrays.fill(angleHist, 0f)

        val cxMin = (w * 0.16f).toInt()
        val cxMax = (w * 0.84f).toInt()
        val cyMin = (h * 0.16f).toInt()
        val cyMax = (h * 0.84f).toInt()

        for (y in 5 until h - 5 step 2) {
            val row = y * w
            val inCy = y in cyMin..cyMax
            for (x in 5 until w - 5 step 2) {
                val i = row + x
                if (ws.edgeState[i] != 2.toByte()) continue
                val m = ws.nms[i]
                if (m < globalLow) continue
                val invM = 1f / m
                val nx = ws.gx[i] * invM
                val ny = ws.gy[i] * invM
                val stepDiff = min(
                    perceptualStepContrast(ws, x - nx * 4f, y - ny * 4f, x + nx * 4f, y + ny * 4f),
                    perceptualStepContrast(ws, x - nx * 6f, y - ny * 6f, x + nx * 6f, y + ny * 6f) * 1.2f + 2f
                )
                if (stepDiff < 8f) continue // Suppress thin printed lines with matching paper on both sides

                var deg = Math.toDegrees(atan2(ws.gx[i].toDouble(), -ws.gy[i].toDouble())).toFloat()
                if (deg < 0f) deg += 180f
                if (deg >= 180f) deg -= 180f
                val bin = (deg / 5f).toInt().coerceIn(0, 35)
                val wVal = m * (0.4f + (stepDiff / 45f).coerceAtMost(1.6f))
                angleHist[bin] += wVal
                if (inCy && x in cxMin..cxMax) {
                    centerAngleHist[bin] += wVal
                }
            }
        }

        val smoothGlobal = FloatArray(36) { b ->
            angleHist[(b + 35) % 36] * 0.25f + angleHist[b] * 0.5f + angleHist[(b + 1) % 36] * 0.25f
        }
        val smoothCenter = FloatArray(36) { b ->
            centerAngleHist[(b + 35) % 36] * 0.25f + centerAngleHist[b] * 0.5f + centerAngleHist[(b + 1) % 36] * 0.25f
        }

        val orientationPairs = ArrayList<Pair<Int, Int>>(2)
        pickOrthogonalPeakPair(smoothGlobal)?.let { orientationPairs.add(it) }
        pickOrthogonalPeakPair(smoothCenter)?.let { cPair ->
            val exists = orientationPairs.any { gPair ->
                val d1 = min(abs(gPair.first - cPair.first), 36 - abs(gPair.first - cPair.first))
                val d2 = min(abs(gPair.first - cPair.second), 36 - abs(gPair.first - cPair.second))
                min(d1, d2) < 3
            }
            if (!exists) orientationPairs.add(cPair)
        }

        for ((peak1, peak2) in orientationPairs) {
            val theta1 = (peak1 * 5f + 2.5f) * (PI.toFloat() / 180f)
            val theta2 = (peak2 * 5f + 2.5f) * (PI.toFloat() / 180f)
            val pairs1 = extractParallelLinePairs(ws, theta1, globalLow)
            val pairs2 = extractParallelLinePairs(ws, theta2, globalLow)
            for ((lTop, lBot) in pairs1) {
                for ((lLeft, lRight) in pairs2) {
                    val p0 = intersectLines(lTop, lLeft) ?: continue
                    val p1 = intersectLines(lTop, lRight) ?: continue
                    val p2 = intersectLines(lBot, lRight) ?: continue
                    val p3 = intersectLines(lBot, lLeft) ?: continue
                    val quad = DocumentQuad(p0, p1, p2, p3).normalizedOrder()
                    if (quad.isValid(w, h)) out.add(quad)
                }
            }
        }
    }

    private fun pickOrthogonalPeakPair(hist: FloatArray): Pair<Int, Int>? {
        var peak1 = 0
        for (b in 1 until 36) if (hist[b] > hist[peak1]) peak1 = b
        if (hist[peak1] <= 0f) return null

        var peak2 = -1
        var bestPartner = 0f
        for (b in 0 until 36) {
            val diffBins = min(abs(b - peak1), 36 - abs(b - peak1))
            if (diffBins in 13..23 && hist[b] > bestPartner) {
                bestPartner = hist[b]
                peak2 = b
            }
        }
        return if (peak2 >= 0) peak1 to peak2 else null
    }

    /**
     * Strategy C: Quadrant half-plane perspective line fitting.
     * Independently fits top, bottom, left, and right lines around the image center so steep
     * trapezoid convergence (where opposite edges differ by 20°-45°) still snaps crisply.
     */
    private fun collectPerspectiveQuadrantCandidates(
        ws: Workspace,
        globalLow: Float,
        out: MutableList<DocumentQuad>
    ) {
        val w = ws.w
        val h = ws.h
        val cx = w * 0.5f
        val cy = h * 0.5f

        val topPts = ArrayList<Pt>(96)
        val botPts = ArrayList<Pt>(96)
        val leftPts = ArrayList<Pt>(96)
        val rightPts = ArrayList<Pt>(96)

        for (y in 4 until h - 4 step 2) {
            val row = y * w
            for (x in 4 until w - 4 step 2) {
                val i = row + x
                if (ws.edgeState[i] != 2.toByte()) continue
                val m = ws.nms[i]
                if (m < globalLow) continue
                val gxi = ws.gx[i]
                val gyi = ws.gy[i]
                val invM = 1f / m
                val nx = gxi * invM
                val ny = gyi * invM
                val stepDiff = min(
                    perceptualStepContrast(ws, x - nx * 4f, y - ny * 4f, x + nx * 4f, y + ny * 4f),
                    perceptualStepContrast(ws, x - nx * 6f, y - ny * 6f, x + nx * 6f, y + ny * 6f) * 1.2f + 2f
                )
                if (stepDiff < 8f) continue

                val weight = m * (0.5f + (stepDiff / 40f).coerceAtMost(1.5f))
                if (abs(gyi) >= abs(gxi)) {
                    // Predominantly horizontal edge -> top or bottom side
                    if (y < cy) topPts.add(Pt(x.toFloat(), y.toFloat(), weight))
                    else botPts.add(Pt(x.toFloat(), y.toFloat(), weight))
                } else {
                    // Predominantly vertical edge -> left or right side
                    if (x < cx) leftPts.add(Pt(x.toFloat(), y.toFloat(), weight))
                    else rightPts.add(Pt(x.toFloat(), y.toFloat(), weight))
                }
            }
        }

        if (topPts.size < 8 || botPts.size < 8 || leftPts.size < 8 || rightPts.size < 8) return
        val lTop = fitWeightedLineRansac(topPts, null, inlierDist = 2.4f, maxAngleFromHoriz = true) ?: return
        val lBot = fitWeightedLineRansac(botPts, null, inlierDist = 2.4f, maxAngleFromHoriz = true) ?: return
        val lLeft = fitWeightedLineRansac(leftPts, null, inlierDist = 2.4f, maxAngleFromHoriz = false) ?: return
        val lRight = fitWeightedLineRansac(rightPts, null, inlierDist = 2.4f, maxAngleFromHoriz = false) ?: return

        val p0 = intersectLines(lTop, lLeft) ?: return
        val p1 = intersectLines(lTop, lRight) ?: return
        val p2 = intersectLines(lBot, lRight) ?: return
        val p3 = intersectLines(lBot, lLeft) ?: return

        val quad = DocumentQuad(p0, p1, p2, p3).normalizedOrder()
        if (quad.isValid(w, h)) out.add(quad)
    }

    private fun extractParallelLinePairs(
        ws: Workspace,
        theta: Float,
        minMag: Float
    ): List<Pair<Line2D, Line2D>> {
        val w = ws.w
        val h = ws.h
        val nx = -sin(theta)
        val ny = cos(theta)
        val maxProj = hypot(w.toFloat(), h.toFloat())
        val centerD = (w * 0.5f) * nx + (h * 0.5f) * ny
        val bins = 96
        val projHist = FloatArray(bins)
        val projSignSum = FloatArray(bins)

        for (y in 5 until h - 5 step 2) {
            val row = y * w
            for (x in 5 until w - 5 step 2) {
                val i = row + x
                if (ws.edgeState[i] != 2.toByte()) continue
                val m = ws.mag[i]
                if (m < minMag) continue
                val signedDot = ws.gx[i] * nx + ws.gy[i] * ny
                val dot = abs(signedDot) / m
                if (dot < 0.86f) continue
                val stepDiff = min(
                    perceptualStepContrast(ws, x - nx * 4f, y - ny * 4f, x + nx * 4f, y + ny * 4f),
                    perceptualStepContrast(ws, x - nx * 6f, y - ny * 6f, x + nx * 6f, y + ny * 6f) * 1.2f + 2f
                )
                if (stepDiff < 8f) continue

                val d = x * nx + y * ny
                val bin = (((d + maxProj) / (2f * maxProj)) * (bins - 1)).toInt().coerceIn(0, bins - 1)
                val wVal = m * (0.4f + (stepDiff / 40f).coerceAtMost(1.6f))
                projHist[bin] += wVal
                val sign = if (signedDot >= 0f) 1f else -1f
                projSignSum[bin] += wVal * sign
            }
        }

        val minSepBins = max(6, ((min(w, h) * 0.14f) / (2f * maxProj) * bins).toInt())
        val peaks = ArrayList<ProjPeak>(6)
        val used = BooleanArray(bins)

        repeat(6) {
            var bestB = -1
            var bestV = 0f
            for (b in 0 until bins) {
                if (!used[b] && projHist[b] > bestV) {
                    bestV = projHist[b]
                    bestB = b
                }
            }
            if (bestB < 0 || bestV <= 0f) return@repeat
            val d = (bestB.toFloat() / (bins - 1)) * (2f * maxProj) - maxProj
            val sign = if (projSignSum[bestB] >= 0f) 1f else -1f
            peaks.add(ProjPeak(bestB, d, bestV, sign))
            val suppress = 1
            for (k in max(0, bestB - suppress)..min(bins - 1, bestB + suppress)) used[k] = true
        }
        if (peaks.size < 2) return emptyList()

        // Rank peak pairs separated by >= minSepBins, rewarding opposite polarity and center bracketing.
        data class ScoredPair(val a: ProjPeak, val b: ProjPeak, val score: Float)
        val scoredPairs = ArrayList<ScoredPair>(15)
        for (i in peaks.indices) {
            for (j in i + 1 until peaks.size) {
                val pA = peaks[i]
                val pB = peaks[j]
                val binGap = abs(pA.bin - pB.bin)
                if (binGap < minSepBins) continue
                val polarityBonus = if (pA.stepSign * pB.stepSign < 0f) 1.35f else 0.75f
                val spanBonus = 1f + (binGap.toFloat() / bins) * 0.35f
                val loD = min(pA.d, pB.d)
                val hiD = max(pA.d, pB.d)
                val bracketsCenter = if (centerD in loD..hiD) 1.22f else 0.85f
                val pairScore = (pA.score + pB.score) * polarityBonus * spanBonus * bracketsCenter
                scoredPairs.add(ScoredPair(pA, pB, pairScore))
            }
        }
        if (scoredPairs.isEmpty()) return emptyList()

        val band = max(6f, maxProj * 0.035f)
        return scoredPairs.sortedByDescending { it.score }
            .take(2)
            .map { pair ->
                val l1 = fitLineNearProjection(ws, nx, ny, pair.a.d, band, minMag) ?: Line2D(nx, ny, -pair.a.d)
                val l2 = fitLineNearProjection(ws, nx, ny, pair.b.d, band, minMag) ?: Line2D(nx, ny, -pair.b.d)
                l1 to l2
            }
    }

    private fun fitLineNearProjection(
        ws: Workspace,
        nx: Float,
        ny: Float,
        targetD: Float,
        band: Float,
        minMag: Float
    ): Line2D? {
        val pts = ArrayList<Pt>(64)
        val w = ws.w
        val h = ws.h
        for (y in 4 until h - 4) {
            val row = y * w
            for (x in 4 until w - 4) {
                val i = row + x
                if (ws.edgeState[i] != 2.toByte()) continue
                val m = ws.mag[i]
                if (m < minMag) continue
                val dot = abs(ws.gx[i] * nx + ws.gy[i] * ny) / m
                if (dot < 0.82f) continue
                val d = x * nx + y * ny
                if (abs(d - targetD) <= band) {
                    val stepDiff = perceptualStepContrast(ws, x - nx * 4f, y - ny * 4f, x + nx * 4f, y + ny * 4f)
                    pts.add(Pt(x.toFloat(), y.toFloat(), m * (0.4f + (stepDiff / 45f).coerceAtMost(1.5f))))
                }
            }
        }
        return if (pts.size >= 8) fitWeightedLineRansac(pts, null) else null
    }

    /**
     * Strategy D: Center-outward ray casting emitting BOTH the first layer surface boundary
     * (isolating the topmost sheet on overlapping messy stacks) and strongest contrast boundary.
     */
    private fun collectCenterRayCandidates(
        ws: Workspace,
        globalLow: Float,
        out: MutableList<DocumentQuad>
    ) {
        val w = ws.w
        val h = ws.h
        val seeds = arrayOf(0.50f to 0.50f, 0.42f to 0.50f, 0.58f to 0.50f)
        val rayCount = 48
        val bestXs = IntArray(rayCount)
        val bestYs = IntArray(rayCount)
        val firstXs = IntArray(rayCount)
        val firstYs = IntArray(rayCount)
        val hullIdx = IntArray(rayCount)

        for ((seedIdx, seedPair) in seeds.withIndex()) {
            val sx = w * seedPair.first
            val sy = h * seedPair.second
            val seedY = sampleSmooth(ws, sx, sy)
            val seedU = if (ws.hasChroma) sampleU(ws, sx, sy) else 0f
            val seedV = if (ws.hasChroma) sampleV(ws, sx, sy) else 0f
            var bestHitCount = 0
            var firstHitCount = 0

            for (r in 0 until rayCount) {
                val angle = (r.toFloat() / rayCount) * (2f * PI.toFloat())
                val dx = cos(angle)
                val dy = sin(angle)
                val maxDist = hypot(w.toFloat(), h.toFloat()) * 0.78f

                var bestX = -1
                var bestY = -1
                var bestScore = 0f

                var firstX = -1
                var firstY = -1
                var firstScore = 0f
                var firstConfirmDist = Float.POSITIVE_INFINITY

                val minFirstHitDist = min(w, h) * 0.14f
                var step = 10f
                while (step < maxDist) {
                    val px = (sx + dx * step).roundToInt()
                    val py = (sy + dy * step).roundToInt()
                    if (px !in 4 until w - 4 || py !in 4 until h - 4) break

                    val idx = py * w + px
                    val m = ws.mag[idx]
                    if (m >= globalLow * 0.80f) {
                        val align = abs(ws.gx[idx] * dx + ws.gy[idx] * dy) / m
                        if (align >= 0.68f) {
                            val inX = px - dx * 5f
                            val inY = py - dy * 5f
                            val outX = px + dx * 5f
                            val outY = py + dy * 5f
                            val farOutX = px + dx * 10f
                            val farOutY = py + dy * 10f
                            val contrast = perceptualStepContrast(ws, inX, inY, outX, outY)
                            val farContrast = if (farOutX in 1f..(w - 2f) && farOutY in 1f..(h - 2f)) {
                                perceptualStepContrast(ws, inX, inY, farOutX, farOutY)
                            } else {
                                contrast
                            }
                            val matchesSeed = if (ws.hasChroma) {
                                hypot(
                                    sampleSmooth(ws, inX, inY) - seedY,
                                    1.45f * hypot(sampleU(ws, inX, inY) - seedU, sampleV(ws, inX, inY) - seedV)
                                ) < 52f
                            } else {
                                abs(sampleSmooth(ws, inX, inY) - seedY) < 42f
                            }
                            if (contrast >= 11f && farContrast >= 10f && matchesSeed) {
                                val score = m + contrast * 2f
                                if (score > bestScore) {
                                    bestScore = score
                                    bestX = px
                                    bestY = py
                                }
                                if (seedIdx == 0 && step >= minFirstHitDist) {
                                    if (firstConfirmDist.isInfinite()) {
                                        firstConfirmDist = step
                                    }
                                    if (step <= firstConfirmDist + 5f && score > firstScore) {
                                        firstScore = score
                                        firstX = px
                                        firstY = py
                                    }
                                }
                            }
                        }
                    }
                    step += 1.5f
                }

                if (bestX >= 0) {
                    bestXs[bestHitCount] = bestX
                    bestYs[bestHitCount] = bestY
                    bestHitCount++
                }
                if (firstX >= 0) {
                    firstXs[firstHitCount] = firstX
                    firstYs[firstHitCount] = firstY
                    firstHitCount++
                }
            }

            if (bestHitCount >= 16) {
                val hullSize = convexHullPrimitive(bestXs, bestYs, bestHitCount, hullIdx, ws.order)
                simplifyHullToQuad(bestXs, bestYs, hullIdx, hullSize)?.let { q ->
                    val norm = q.normalizedOrder()
                    if (norm.isValid(w, h)) out.add(norm)
                }
            }
            if (seedIdx == 0 && firstHitCount >= 16) {
                val hullSize = convexHullPrimitive(firstXs, firstYs, firstHitCount, hullIdx, ws.order)
                simplifyHullToQuad(firstXs, firstYs, hullIdx, hullSize)?.let { q ->
                    val norm = q.normalizedOrder()
                    if (norm.isValid(w, h)) out.add(norm)
                }
            }
        }
    }

    private fun deduplicateProposals(proposals: List<DocumentQuad>, distThreshold: Float): List<DocumentQuad> {
        val unique = ArrayList<DocumentQuad>(proposals.size)
        for (cand in proposals) {
            if (unique.none { it.maxCornerDistance(cand) < distThreshold }) {
                unique.add(cand)
            }
        }
        return unique
    }

    private fun fitQuadByRansacSides(
        proposal: DocumentQuad,
        ws: Workspace,
        minMag: Float
    ): DocumentQuad? {
        val pts = proposal.points()
        val lines = arrayOfNulls<Line2D>(4)
        val w = ws.w
        val h = ws.h

        for (side in 0 until 4) {
            val a = pts[side]
            val b = pts[(side + 1) and 3]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len = hypot(dx, dy)
            if (len < 12f) return null
            val ux = dx / len
            val uy = dy / len
            val nx = -uy
            val ny = ux

            val tightCorridor = 4.5f
            val wideCorridor = max(5.5f, len * 0.07f).coerceAtMost(11f)
            val ext = len * 0.12f
            val minX = (min(a.x, b.x) - wideCorridor - ext).toInt().coerceIn(3, w - 4)
            val maxX = (max(a.x, b.x) + wideCorridor + ext).toInt().coerceIn(3, w - 4)
            val minY = (min(a.y, b.y) - wideCorridor - ext).toInt().coerceIn(3, h - 4)
            val maxY = (max(a.y, b.y) + wideCorridor + ext).toInt().coerceIn(3, h - 4)

            val tightPts = ArrayList<Pt>(64)
            val widePts = ArrayList<Pt>(64)
            for (y in minY..maxY) {
                val row = y * w
                for (x in minX..maxX) {
                    val idx = row + x
                    val m = ws.nms[idx]
                    if (m < minMag * 0.80f) continue
                    val vx = x - a.x
                    val vy = y - a.y
                    val along = vx * ux + vy * uy
                    if (along < -ext || along > len + ext) continue
                    val perp = abs(vx * nx + vy * ny)
                    if (perp > wideCorridor) continue

                    val align = abs(ws.gx[idx] * nx + ws.gy[idx] * ny) / m
                    if (align >= 0.70f) {
                        val stepDiff = min(
                            perceptualStepContrast(ws, x - nx * 4f, y - ny * 4f, x + nx * 4f, y + ny * 4f),
                            perceptualStepContrast(ws, x - nx * 6f, y - ny * 6f, x + nx * 6f, y + ny * 6f) * 1.2f + 2f
                        )
                        val wPt = m * (0.20f + (stepDiff / 45f).coerceAtMost(1.8f))
                        val pt = Pt(x.toFloat(), y.toFloat(), wPt)
                        if (perp <= tightCorridor) tightPts.add(pt)
                        widePts.add(pt)
                    }
                }
            }
            val sidePts = if (tightPts.size >= 8) tightPts else widePts

            val fallbackLine = normalizeLine(nx, ny, -(a.x * nx + a.y * ny))
            lines[side] = if (sidePts.size >= 6) {
                fitWeightedLineRansac(sidePts, fallbackLine) ?: fallbackLine
            } else {
                fallbackLine
            }
        }

        val l0 = lines[0] ?: return null
        val l1 = lines[1] ?: return null
        val l2 = lines[2] ?: return null
        val l3 = lines[3] ?: return null

        val c0 = intersectLines(l3, l0) ?: return null
        val c1 = intersectLines(l0, l1) ?: return null
        val c2 = intersectLines(l1, l2) ?: return null
        val c3 = intersectLines(l2, l3) ?: return null

        return DocumentQuad(c0, c1, c2, c3).normalizedOrder()
    }

    private fun fitWeightedLineRansac(
        pts: List<Pt>,
        guide: Line2D?,
        inlierDist: Float = 1.9f,
        maxAngleFromHoriz: Boolean? = null
    ): Line2D? {
        val count = pts.size
        if (count < 2) return null

        var bestLine: Line2D? = null
        var bestScore = -1f
        val iterations = min(36, count * (count - 1) / 2)

        var seed = 17
        for (iter in 0 until iterations) {
            seed = (seed * 1103515245 + 12345) and 0x7fffffff
            val i1 = seed % count
            seed = (seed * 1103515245 + 12345) and 0x7fffffff
            var i2 = seed % count
            if (i2 == i1) i2 = (i1 + max(1, count / 3)) % count

            val p1 = pts[i1]
            val p2 = pts[i2]
            val dx = p2.x - p1.x
            val dy = p2.y - p1.y
            val len = hypot(dx, dy)
            if (len < 6f) continue

            val a = -dy / len
            val b = dx / len
            if (maxAngleFromHoriz != null) {
                if (maxAngleFromHoriz && abs(b) < 0.60f) continue
                if (!maxAngleFromHoriz && abs(a) < 0.60f) continue
            }
            if (guide != null) {
                val cosDiff = abs(a * guide.a + b * guide.b)
                if (cosDiff < 0.90f) continue
            }
            val c = -(a * p1.x + b * p1.y)

            var score = 0f
            var inliers = 0
            for (k in 0 until count) {
                val p = pts[k]
                val d = abs(a * p.x + b * p.y + c)
                if (d <= inlierDist) {
                    score += p.w * (1f - d / (inlierDist * 1.5f))
                    inliers++
                }
            }
            if (inliers >= 4 && score > bestScore) {
                bestScore = score
                bestLine = Line2D(a, b, c)
            }
        }

        val coarse = bestLine ?: return guide
        return refineLineTotalLeastSquares(pts, coarse, inlierDist * 1.2f) ?: coarse
    }

    private fun refineLineTotalLeastSquares(pts: List<Pt>, coarse: Line2D, threshold: Float): Line2D? {
        var sumW = 0f
        var meanX = 0f
        var meanY = 0f
        for (p in pts) {
            if (abs(coarse.a * p.x + coarse.b * p.y + coarse.c) <= threshold) {
                sumW += p.w
                meanX += p.x * p.w
                meanY += p.y * p.w
            }
        }
        if (sumW <= 0f) return null
        meanX /= sumW
        meanY /= sumW

        var sxx = 0f
        var syy = 0f
        var sxy = 0f
        for (p in pts) {
            if (abs(coarse.a * p.x + coarse.b * p.y + coarse.c) <= threshold) {
                val dx = p.x - meanX
                val dy = p.y - meanY
                sxx += p.w * dx * dx
                syy += p.w * dy * dy
                sxy += p.w * dx * dy
            }
        }
        val phi = 0.5 * atan2((2f * sxy).toDouble(), (sxx - syy).toDouble())
        val nx = -sin(phi).toFloat()
        val ny = cos(phi).toFloat()
        val c = -(nx * meanX + ny * meanY)
        return Line2D(nx, ny, c)
    }

    /**
     * Snaps each side onto the strongest step-validated Sobel ridge along its normal.
     * Downweights inner printed lines where both sides of the edge are the same paper surface.
     */
    private fun snapQuadToSobelEdges(
        quad: DocumentQuad,
        ws: Workspace,
        minMag: Float
    ): DocumentQuad {
        val pts = quad.points()
        val snappedLines = arrayOfNulls<Line2D>(4)
        val stations = 28
        val searchRadius = 4
        val shifts = FloatArray(stations)
        val stationX = FloatArray(stations)
        val stationY = FloatArray(stations)
        val stationW = FloatArray(stations)

        // Estimate dominant inward-minus-outward vector across the proposal to reject opposite-polarity printed borders.
        var sumDy = 0f
        var sumDu = 0f
        var sumDv = 0f
        for (side in 0 until 4) {
            val a = pts[side]
            val b = pts[(side + 1) and 3]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len = hypot(dx, dy).coerceAtLeast(1f)
            val inX = -dy / len
            val inY = dx / len
            for (k in 1..4) {
                val t = k / 5f
                val px = a.x + dx * t
                val py = a.y + dy * t
                sumDy += sampleSmooth(ws, px + inX * 5f, py + inY * 5f) - sampleSmooth(ws, px - inX * 5f, py - inY * 5f)
                if (ws.hasChroma) {
                    sumDu += sampleU(ws, px + inX * 5f, py + inY * 5f) - sampleU(ws, px - inX * 5f, py - inY * 5f)
                    sumDv += sampleV(ws, px + inX * 5f, py + inY * 5f) - sampleV(ws, px - inX * 5f, py - inY * 5f)
                }
            }
        }
        val useYSign = abs(sumDy) >= 8f * 16f

        for (side in 0 until 4) {
            val a = pts[side]
            val b = pts[(side + 1) and 3]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len = hypot(dx, dy).coerceAtLeast(1f)
            // Clockwise ordering: (-dy/len, dx/len) points inward.
            val nx = -dy / len
            val ny = dx / len

            var validCount = 0
            for (s in 0 until stations) {
                val t = 0.06f + (s.toFloat() / (stations - 1)) * 0.88f
                val bx = a.x + dx * t
                val by = a.y + dy * t

                var bestStep = 0
                var bestStepScore = 0f
                var bestRawMag = 0f
                for (step in -searchRadius..searchRadius) {
                    val px = bx + nx * step
                    val py = by + ny * step
                    val sx = px.roundToInt()
                    val sy = py.roundToInt()
                    if (sx !in 2 until ws.w - 2 || sy !in 2 until ws.h - 2) continue
                    val idx = sy * ws.w + sx
                    val m = ws.mag[idx]
                    if (m <= minMag * 0.70f) continue
                    val signedDot = ws.gx[idx] * nx + ws.gy[idx] * ny
                    val align = abs(signedDot) / m
                    if (align < 0.68f) continue

                    // Check polarity when luma transition is clear
                    val stepY = sampleSmooth(ws, px + nx * 4f, py + ny * 4f) - sampleSmooth(ws, px - nx * 4f, py - ny * 4f)
                    if (useYSign && stepY * sumDy < -12f * 16f) continue

                    val stepDiff = perceptualStepContrast(ws, px - nx * 4f, py - ny * 4f, px + nx * 4f, py + ny * 4f)
                    val farOutDiff = perceptualStepContrast(ws, px - nx * 6f, py - ny * 6f, px + nx * 5f, py + ny * 5f)
                    val effDiff = min(stepDiff, farOutDiff * 1.25f + 4f)
                    val stepWeight = if (effDiff < 8f) 0.18f else 0.65f + (effDiff / 45f).coerceAtMost(1.35f)
                    val proximityWeight = 1f - 0.06f * abs(step)
                    val score = m * align * stepWeight * proximityWeight
                    if (score > bestStepScore) {
                        bestStepScore = score
                        bestRawMag = m
                        bestStep = step
                    }
                }
                if (bestStepScore > 0f && bestRawMag > minMag * 0.70f) {
                    val mPrev = sampleAlignedMag(ws, bx + nx * (bestStep - 1), by + ny * (bestStep - 1), nx, ny)
                    val mNext = sampleAlignedMag(ws, bx + nx * (bestStep + 1), by + ny * (bestStep + 1), nx, ny)
                    val denom = mPrev - 2f * bestRawMag + mNext
                    val sub = if (denom < -1e-3f) {
                        (0.5f * (mPrev - mNext) / denom).coerceIn(-0.5f, 0.5f)
                    } else {
                        0f
                    }
                    val refinedOff = bestStep + sub
                    shifts[validCount] = refinedOff
                    stationX[validCount] = bx + nx * refinedOff
                    stationY[validCount] = by + ny * refinedOff
                    stationW[validCount] = bestStepScore
                    validCount++
                }
            }

            if (validCount >= 6) {
                val sortedShifts = shifts.copyOf(validCount)
                sortedShifts.sort()
                val medianShift = sortedShifts[validCount / 2]

                val inlierPts = ArrayList<Pt>(validCount)
                for (k in 0 until validCount) {
                    if (abs(shifts[k] - medianShift) <= 1.7f) {
                        inlierPts.add(Pt(stationX[k], stationY[k], stationW[k]))
                    }
                }
                val fallback = normalizeLine(
                    nx,
                    ny,
                    -((a.x + nx * medianShift) * nx + (a.y + ny * medianShift) * ny)
                )
                snappedLines[side] = if (inlierPts.size >= 8) {
                    val refit = refineLineTotalLeastSquares(inlierPts, fallback, 2.0f)
                    if (refit != null && abs(refit.a * fallback.a + refit.b * fallback.b) >= 0.96f) {
                        refit
                    } else {
                        fallback
                    }
                } else {
                    fallback
                }
            } else {
                snappedLines[side] = normalizeLine(nx, ny, -(a.x * nx + a.y * ny))
            }
        }

        val l0 = snappedLines[0] ?: return quad
        val l1 = snappedLines[1] ?: return quad
        val l2 = snappedLines[2] ?: return quad
        val l3 = snappedLines[3] ?: return quad

        val c0 = intersectLines(l3, l0) ?: return quad
        val c1 = intersectLines(l0, l1) ?: return quad
        val c2 = intersectLines(l1, l2) ?: return quad
        val c3 = intersectLines(l2, l3) ?: return quad

        val candidate = DocumentQuad(c0, c1, c2, c3).normalizedOrder()
        return if (candidate.isValid(ws.w, ws.h)) candidate else quad
    }

    private fun sampleAlignedMag(ws: Workspace, fx: Float, fy: Float, nx: Float, ny: Float): Float {
        val sx = fx.roundToInt()
        val sy = fy.roundToInt()
        if (sx !in 1 until ws.w - 1 || sy !in 1 until ws.h - 1) return 0f
        val idx = sy * ws.w + sx
        val m = ws.mag[idx]
        if (m <= 1f) return 0f
        val align = abs(ws.gx[idx] * nx + ws.gy[idx] * ny) / m
        return if (align >= 0.65f) m else 0f
    }

    private fun scoreQuadCandidate(
        quad: DocumentQuad,
        ws: Workspace,
        globalLow: Float,
        globalHigh: Float,
        prevSmall: DocumentQuad? = null
    ): DocumentQuad? {
        val pts = quad.points()
        val w = ws.w
        val h = ws.h

        val sideScores = FloatArray(4)
        var sumContinuity = 0f
        var sumBorderDiff = 0f
        var overallInsideMinusOutsideY = 0f
        var overallInsideMinusOutsideU = 0f
        var overallInsideMinusOutsideV = 0f
        val sideSignedDiffY = FloatArray(4)
        val sidePerceptualDiff = FloatArray(4)

        val stations = 26
        val magScale = max(130f, globalHigh * 2.6f)
        val innerSamples = FloatArray(4 * stations)
        val diffYSamples = FloatArray(4 * stations)
        val diffUSamples = FloatArray(4 * stations)
        val diffVSamples = FloatArray(4 * stations)
        var innerSampleCount = 0
        var diffSampleCount = 0

        for (side in 0 until 4) {
            val a = pts[side]
            val b = pts[(side + 1) and 3]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len = hypot(dx, dy).coerceAtLeast(1f)
            val inX = -dy / len
            val inY = dx / len

            var activeStations = 0
            var posGrad = 0
            var negGrad = 0
            var magAcc = 0f
            var diffYAcc = 0f
            var diffUAcc = 0f
            var diffVAcc = 0f
            var diffPercAcc = 0f
            var diffStations = 0

            for (s in 0 until stations) {
                val t = 0.06f + (s.toFloat() / (stations - 1)) * 0.88f
                val px = a.x + dx * t
                val py = a.y + dy * t

                var bestAlignedMag = 0f
                var bestSignedDot = 0f
                for (off in -1..1) {
                    val sx = (px + inX * off).roundToInt()
                    val sy = (py + inY * off).roundToInt()
                    if (sx !in 1 until w - 1 || sy !in 1 until h - 1) continue
                    val idx = sy * w + sx
                    val m = ws.mag[idx]
                    if (m <= 1f) continue
                    val signedDot = ws.gx[idx] * inX + ws.gy[idx] * inY
                    val align = abs(signedDot) / m
                    if (align >= 0.70f && m * align > bestAlignedMag) {
                        bestAlignedMag = m * align
                        bestSignedDot = signedDot
                    }
                }

                if (bestAlignedMag >= globalLow * 0.78f) {
                    activeStations++
                    if (bestSignedDot >= 0f) posGrad++ else negGrad++
                    magAcc += (bestAlignedMag / magScale).coerceIn(0f, 1f)
                }

                val inX1 = px + inX * 4f
                val inY1 = py + inY * 4f
                val outX1 = px - inX * 4f
                val outY1 = py - inY * 4f
                val inX2 = px + inX * 10f
                val inY2 = py + inY * 10f
                val outX2 = px - inX * 10f
                val outY2 = py - inY * 10f
                if (inX2 in 1f..(w - 2f) && inY2 in 1f..(h - 2f) &&
                    outX2 in 1f..(w - 2f) && outY2 in 1f..(h - 2f)
                ) {
                    val innerY = 0.5f * (sampleSmooth(ws, inX1, inY1) + sampleSmooth(ws, inX2, inY2))
                    val outerY = 0.5f * (sampleSmooth(ws, outX1, outY1) + sampleSmooth(ws, outX2, outY2))
                    val dY = innerY - outerY
                    val dU: Float
                    val dV: Float
                    val dPerc: Float
                    if (ws.hasChroma) {
                        val innerU = 0.5f * (sampleU(ws, inX1, inY1) + sampleU(ws, inX2, inY2))
                        val outerU = 0.5f * (sampleU(ws, outX1, outY1) + sampleU(ws, outX2, outY2))
                        val innerV = 0.5f * (sampleV(ws, inX1, inY1) + sampleV(ws, inX2, inY2))
                        val outerV = 0.5f * (sampleV(ws, outX1, outY1) + sampleV(ws, outX2, outY2))
                        dU = innerU - outerU
                        dV = innerV - outerV
                        dPerc = hypot(dY, 1.45f * hypot(dU, dV))
                    } else {
                        dU = 0f
                        dV = 0f
                        dPerc = abs(dY)
                    }
                    // Verify 5.5px-6px outside band as well so a thin inner frame (with paper outside it) is rejected.
                    val midOutDiff = perceptualStepContrast(ws, px + inX * 5f, py + inY * 5f, px - inX * 6f, py - inY * 6f)
                    val farDiff = perceptualStepContrast(ws, inX2, inY2, outX2, outY2)
                    val blendedPerc = min(dPerc, min(midOutDiff, farDiff) * 1.45f + 4f)
                    diffYAcc += dY
                    diffUAcc += dU
                    diffVAcc += dV
                    diffPercAcc += blendedPerc
                    diffStations++
                    innerSamples[innerSampleCount++] = innerY
                    diffYSamples[diffSampleCount] = dY
                    diffUSamples[diffSampleCount] = dU
                    diffVSamples[diffSampleCount] = dV
                    diffSampleCount++
                } else if (inX1 in 1f..(w - 2f) && inY1 in 1f..(h - 2f) &&
                    outX1 in 1f..(w - 2f) && outY1 in 1f..(h - 2f)
                ) {
                    val innerY = 0.5f * (sampleSmooth(ws, inX1, inY1) + sampleSmooth(ws, px + inX * 7f, py + inY * 7f))
                    val outerY = 0.5f * (sampleSmooth(ws, outX1, outY1) + sampleSmooth(ws, px - inX * 7f, py - inY * 7f))
                    val dY = innerY - outerY
                    val dU: Float
                    val dV: Float
                    val dPerc: Float
                    if (ws.hasChroma) {
                        val innerU = 0.5f * (sampleU(ws, inX1, inY1) + sampleU(ws, px + inX * 7f, py + inY * 7f))
                        val outerU = 0.5f * (sampleU(ws, outX1, outY1) + sampleU(ws, px - inX * 7f, py - inY * 7f))
                        val innerV = 0.5f * (sampleV(ws, inX1, inY1) + sampleV(ws, px + inX * 7f, py + inY * 7f))
                        val outerV = 0.5f * (sampleV(ws, outX1, outY1) + sampleV(ws, px - inX * 7f, py - inY * 7f))
                        dU = innerU - outerU
                        dV = innerV - outerV
                        dPerc = hypot(dY, 1.45f * hypot(dU, dV))
                    } else {
                        dU = 0f
                        dV = 0f
                        dPerc = abs(dY)
                    }
                    diffYAcc += dY
                    diffUAcc += dU
                    diffVAcc += dV
                    diffPercAcc += dPerc
                    diffStations++
                    innerSamples[innerSampleCount++] = innerY
                    diffYSamples[diffSampleCount] = dY
                    diffUSamples[diffSampleCount] = dU
                    diffVSamples[diffSampleCount] = dV
                    diffSampleCount++
                }
            }

            val continuity = activeStations.toFloat() / stations
            val polarityConsistency = if (activeStations == 0) 0f else max(posGrad, negGrad).toFloat() / activeStations
            val meanStrength = (magAcc / stations).coerceIn(0f, 1f)
            val meanDiffY = if (diffStations > 0) diffYAcc / diffStations else 0f
            val meanDiffU = if (diffStations > 0) diffUAcc / diffStations else 0f
            val meanDiffV = if (diffStations > 0) diffVAcc / diffStations else 0f
            val meanDiffPerc = if (diffStations > 0) diffPercAcc / diffStations else 0f

            sideSignedDiffY[side] = meanDiffY
            sidePerceptualDiff[side] = meanDiffPerc
            overallInsideMinusOutsideY += meanDiffY
            overallInsideMinusOutsideU += meanDiffU
            overallInsideMinusOutsideV += meanDiffV

            val borderDiffScore = (meanDiffPerc / 36f).coerceIn(0f, 1f)
            sideScores[side] = (
                continuity * 0.42f +
                    polarityConsistency * 0.23f +
                    meanStrength * 0.20f +
                    borderDiffScore * 0.15f
                ).coerceIn(0f, 1f)

            sumContinuity += continuity
            sumBorderDiff += borderDiffScore
        }

        val scoresObj = SideScores(sideScores[0], sideScores[1], sideScores[2], sideScores[3])
        val avgContinuity = sumContinuity * 0.25f
        val avgBorderDiff = sumBorderDiff * 0.25f

        if (avgContinuity < 0.34f) return null
        if (scoresObj.strongSidesCount(0.38f) < 3) return null
        if (scoresObj.minScore() < 0.18f) return null

        // Real documents differ from background in brightness OR chroma (rejects tile grout lines & inner white-on-white frames).
        val meanAbsPercDiff = (sidePerceptualDiff[0] + sidePerceptualDiff[1] + sidePerceptualDiff[2] + sidePerceptualDiff[3]) * 0.25f
        if (meanAbsPercDiff < 10f) return null

        // Perceptual polarity consistency (supports both luma polarity and chroma vector polarity).
        if (diffSampleCount >= 16) {
            val vecNorm = sqrt(
                overallInsideMinusOutsideY * overallInsideMinusOutsideY +
                    1.45f * 1.45f * (overallInsideMinusOutsideU * overallInsideMinusOutsideU + overallInsideMinusOutsideV * overallInsideMinusOutsideV)
            ).coerceAtLeast(1e-3f)
            val expY = overallInsideMinusOutsideY / vecNorm
            val expU = (overallInsideMinusOutsideU * 1.45f) / vecNorm
            val expV = (overallInsideMinusOutsideV * 1.45f) / vecNorm

            var consistentRim = 0
            var posStrongY = 0
            var negStrongY = 0
            for (k in 0 until diffSampleCount) {
                val proj = diffYSamples[k] * expY + (diffUSamples[k] * 1.45f) * expU + (diffVSamples[k] * 1.45f) * expV
                if (proj >= 5f) consistentRim++
                if (diffYSamples[k] >= 14f) posStrongY++
                if (diffYSamples[k] <= -14f) negStrongY++
            }
            if (consistentRim.toFloat() / diffSampleCount < 0.54f) return null
            if (posStrongY >= diffSampleCount * 0.34f && negStrongY >= diffSampleCount * 0.34f) return null
        }

        // Core interior grid & periodic transition check: rejects 2D keyboards/tiles without blocking single inner printed borders!
        if (isRepeating2dGridClutter(quad, ws)) return null

        val rimUniformity = if (innerSampleCount >= 16) {
            innerSamples.sort(0, innerSampleCount)
            val medianInner = innerSamples[innerSampleCount / 2]
            var madSum = 0f
            for (k in 0 until innerSampleCount) madSum += abs(innerSamples[k] - medianInner)
            val mad = madSum / innerSampleCount
            (1f - (mad / 45f)).coerceIn(0f, 1f)
        } else {
            0.5f
        }
        val sheetPurity = computeInteriorSheetPurity(quad, ws)
        val foregroundPurityScore = rimUniformity * 0.45f + sheetPurity * 0.55f

        val geometryScore = computeGeometryScore(quad)
        val areaRatio = quad.area() / (w.toFloat() * h.toFloat())
        val areaScore = when {
            areaRatio < 0.12f -> (areaRatio / 0.12f) * 0.75f
            areaRatio > 0.85f -> ((1f - areaRatio) / 0.15f).coerceIn(0.35f, 0.85f)
            else -> 0.82f + 0.18f * (1f - abs(areaRatio - 0.45f) / 0.40f)
        }.coerceIn(0f, 1f)

        val centerScore = if (avgContinuity >= 0.45f && scoresObj.minScore() >= 0.30f && meanAbsPercDiff >= 14f) {
            computeCenterPriority(quad, w, h)
        } else {
            0f
        }

        val temporalBonus = if (prevSmall != null) {
            val diag = hypot(quad.tr.x - quad.bl.x, quad.tr.y - quad.bl.y).coerceAtLeast(1f)
            val relDist = (quad.maxCornerDistance(prevSmall) / diag).coerceIn(0f, 1f)
            (1f - relDist * 4f).coerceIn(0f, 1f) * 0.05f
        } else {
            0f
        }

        val totalScore = (
            scoresObj.average() * 0.38f +
                scoresObj.minScore() * 0.16f +
                avgBorderDiff * 0.13f +
                geometryScore * 0.12f +
                foregroundPurityScore * 0.08f +
                areaScore * 0.06f +
                centerScore * 0.05f +
                temporalBonus
            ).coerceIn(0f, 1f)

        return quad.copy(confidence = totalScore, sideScores = scoresObj)
    }

    /**
     * Checks whether the interior [0.20..0.80] represents one continuous sheet surface rather than
     * a composite of overlapping papers/desk wedges. Samples a 3-point local envelope per cell
     * so thin printed text lines on the sheet never reduce purity.
     */
    private fun computeInteriorSheetPurity(quad: DocumentQuad, ws: Workspace): Float {
        val cx = (quad.tl.x + quad.tr.x + quad.br.x + quad.bl.x) * 0.25f
        val cy = (quad.tl.y + quad.tr.y + quad.br.y + quad.bl.y) * 0.25f
        // Center tone envelope across 3x3 micro-cross around quad centroid
        var coreY = sampleSmooth(ws, cx, cy)
        var coreU = if (ws.hasChroma) sampleU(ws, cx, cy) else 0f
        var coreV = if (ws.hasChroma) sampleV(ws, cx, cy) else 0f
        val centerOffsets = floatArrayOf(-3f, 0f, 3f)
        val cYs = FloatArray(3)
        for (i in 0 until 3) cYs[i] = sampleSmooth(ws, cx + centerOffsets[i], cy)
        cYs.sort()
        coreY = cYs[1]

        var matched = 0
        var total = 0
        for (gy in 0 until 5) {
            val ty = 0.20f + gy * 0.15f
            val lx = quad.tl.x + (quad.bl.x - quad.tl.x) * ty
            val ly = quad.tl.y + (quad.bl.y - quad.tl.y) * ty
            val rx = quad.tr.x + (quad.br.x - quad.tr.x) * ty
            val ry = quad.tr.y + (quad.br.y - quad.tr.y) * ty
            for (gx in 0 until 5) {
                val tx = 0.20f + gx * 0.15f
                val px = lx + (rx - lx) * tx
                val py = ly + (ry - ly) * tx

                var bestDiff = Float.POSITIVE_INFINITY
                for (ox in -2..2 step 2) {
                    val sx = px + ox
                    val sy = py + ox
                    val dY = abs(sampleSmooth(ws, sx, sy) - coreY)
                    val diff = if (ws.hasChroma) {
                        val dC = hypot(sampleU(ws, sx, sy) - coreU, sampleV(ws, sx, sy) - coreV)
                        hypot(dY, 1.45f * dC)
                    } else {
                        dY
                    }
                    if (diff < bestDiff) bestDiff = diff
                }
                if (bestDiff <= 34f) matched++
                total++
            }
        }
        return if (total > 0) (matched.toFloat() / total).coerceIn(0f, 1f) else 0.5f
    }

    private fun computeCenterPriority(quad: DocumentQuad, w: Int, h: Int): Float {
        val fx = w * 0.5f
        val fy = h * 0.5f
        val qcx = (quad.tl.x + quad.tr.x + quad.br.x + quad.bl.x) * 0.25f
        val qcy = (quad.tl.y + quad.tr.y + quad.br.y + quad.bl.y) * 0.25f
        val distNorm = hypot((qcx - fx) / w.coerceAtLeast(1), (qcy - fy) / h.coerceAtLeast(1))
        val proximity = (1f - distNorm * 2.0f).coerceIn(0f, 0.72f)
        val containsCenter = pointInsideQuad(fx, fy, quad)
        return (proximity + if (containsCenter) 0.28f else 0f).coerceIn(0f, 1f)
    }

    private fun pointInsideQuad(px: Float, py: Float, quad: DocumentQuad): Boolean {
        val pts = quad.points()
        var pos = 0
        var neg = 0
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) and 3]
            val cross = (b.x - a.x) * (py - a.y) - (b.y - a.y) * (px - a.x)
            if (cross >= 0f) pos++ else neg++
        }
        return pos == 4 || neg == 4
    }

    /**
     * Detects dense 2D periodic structures (keyboards, checkerboards, tile grids) across the
     * central core [0.16..0.84] so a single printed document border near the outer rim is never penalized.
     */
    private fun isRepeating2dGridClutter(quad: DocumentQuad, ws: Workspace): Boolean {
        val w = ws.w
        val h = ws.h
        var sumGx = 0f
        var sumGy = 0f
        var coreStrong = 0
        var coreSamples = 0
        val coreGrid = 16
        val coreThreshold = 20f

        for (gy in 0 until coreGrid) {
            val ty = 0.16f + (gy / (coreGrid - 1f)) * 0.68f
            val lx = quad.tl.x + (quad.bl.x - quad.tl.x) * ty
            val ly = quad.tl.y + (quad.bl.y - quad.tl.y) * ty
            val rx = quad.tr.x + (quad.br.x - quad.tr.x) * ty
            val ry = quad.tr.y + (quad.br.y - quad.tr.y) * ty
            for (gx in 0 until coreGrid) {
                val tx = 0.16f + (gx / (coreGrid - 1f)) * 0.68f
                val sx = (lx + (rx - lx) * tx).roundToInt()
                val sy = (ly + (ry - ly) * tx).roundToInt()
                if (sx in 2 until w - 2 && sy in 2 until h - 2) {
                    val idx = sy * w + sx
                    coreSamples++
                    if (ws.mag[idx] >= coreThreshold) coreStrong++
                    sumGx += abs(ws.gx[idx])
                    sumGy += abs(ws.gy[idx])
                }
            }
        }
        val coreDensity = if (coreSamples > 0) coreStrong.toFloat() / coreSamples else 0f
        val dirBalance = if (max(sumGx, sumGy) > 1f) min(sumGx, sumGy) / max(sumGx, sumGy) else 0f

        // Measure bidirectional high-contrast periodic reversals along 5 horizontal + 5 vertical core scanlines.
        val steps = 40
        var hReversalAvg = 0f
        var vReversalAvg = 0f
        for (k in 0 until 5) {
            val ty = 0.22f + k * 0.14f
            val lx = quad.tl.x + (quad.bl.x - quad.tl.x) * ty
            val ly = quad.tl.y + (quad.bl.y - quad.tl.y) * ty
            val rx = quad.tr.x + (quad.br.x - quad.tr.x) * ty
            val ry = quad.tr.y + (quad.br.y - quad.tr.y) * ty
            hReversalAvg += countScanlineReversals(ws, lx, ly, rx, ry, steps)

            val tx = 0.22f + k * 0.14f
            val topX = quad.tl.x + (quad.tr.x - quad.tl.x) * tx
            val topY = quad.tl.y + (quad.tr.y - quad.tl.y) * tx
            val botX = quad.bl.x + (quad.br.x - quad.bl.x) * tx
            val botY = quad.bl.y + (quad.br.y - quad.bl.y) * tx
            vReversalAvg += countScanlineReversals(ws, topX, topY, botX, botY, steps)
        }
        hReversalAvg /= 5f
        vReversalAvg /= 5f

        if (coreDensity > 0.24f && dirBalance > 0.58f && hReversalAvg >= 4f && vReversalAvg >= 3.5f) {
            return true
        }
        if (hReversalAvg >= 6f && vReversalAvg >= 5f && dirBalance > 0.50f) {
            return true
        }

        // Reject small rectangular sub-patches (e.g. a 2x3 cluster of keys/tiles) embedded inside a
        // larger periodic 2D grid background without flagging actual documents on tiled desks.
        val areaRatio = quad.area() / (w.toFloat() * h.toFloat())
        if (areaRatio < 0.28f && dirBalance > 0.48f) {
            val qcx = (quad.tl.x + quad.tr.x + quad.br.x + quad.bl.x) * 0.25f
            val qcy = (quad.tl.y + quad.tr.y + quad.br.y + quad.bl.y) * 0.25f
            fun expandPt(p: PointF2): PointF2 = PointF2(
                (qcx + (p.x - qcx) * 2.1f).coerceIn(3f, (w - 4).toFloat()),
                (qcy + (p.y - qcy) * 2.1f).coerceIn(3f, (h - 4).toFloat())
            )
            val eTl = expandPt(quad.tl)
            val eTr = expandPt(quad.tr)
            val eBr = expandPt(quad.br)
            val eBl = expandPt(quad.bl)
            var hExp = 0f
            var vExp = 0f
            for (k in 0 until 5) {
                val ty = 0.20f + k * 0.15f
                hExp += countScanlineReversals(
                    ws,
                    eTl.x + (eBl.x - eTl.x) * ty,
                    eTl.y + (eBl.y - eTl.y) * ty,
                    eTr.x + (eBr.x - eTr.x) * ty,
                    eTr.y + (eBr.y - eTr.y) * ty,
                    steps = 48
                )
                val tx = 0.20f + k * 0.15f
                vExp += countScanlineReversals(
                    ws,
                    eTl.x + (eTr.x - eTl.x) * tx,
                    eTl.y + (eTr.y - eTl.y) * tx,
                    eBl.x + (eBr.x - eBl.x) * tx,
                    eBl.y + (eBr.y - eBl.y) * tx,
                    steps = 48
                )
            }
            hExp /= 5f
            vExp /= 5f
            if (hExp >= 6f && vExp >= 5f) {
                return true
            }
        }
        return false
    }

    private fun countScanlineReversals(
        ws: Workspace,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        steps: Int
    ): Int {
        var minV = 255f
        var maxV = 0f
        var sum = 0f
        val vals = FloatArray(steps)
        for (i in 0 until steps) {
            val t = 0.14f + (i / (steps - 1f)) * 0.72f
            val v = sampleSmooth(ws, x0 + (x1 - x0) * t, y0 + (y1 - y0) * t)
            vals[i] = v
            sum += v
            if (v < minV) minV = v
            if (v > maxV) maxV = v
        }
        val range = maxV - minV
        if (range < 16f) return 0
        val mean = sum / steps
        val thresh = max(4.2f, range * 0.15f)
        var state = 0
        var switches = 0
        for (i in 0 until steps) {
            val d = vals[i] - mean
            val nextState = when {
                d > thresh -> 1
                d < -thresh -> -1
                else -> state
            }
            if (state != 0 && nextState != state) switches++
            if (nextState != 0) state = nextState
        }
        return switches
    }

    private fun perceptualStepContrast(
        ws: Workspace,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float
    ): Float {
        val dY = sampleSmooth(ws, x1, y1) - sampleSmooth(ws, x2, y2)
        if (!ws.hasChroma) return abs(dY)
        val dU = sampleU(ws, x1, y1) - sampleU(ws, x2, y2)
        val dV = sampleV(ws, x1, y1) - sampleV(ws, x2, y2)
        return hypot(dY, 1.45f * hypot(dU, dV))
    }

    private fun computeGeometryScore(quad: DocumentQuad): Float {
        val p = quad.points()
        var anglePenalty = 0f
        val lens = FloatArray(4)
        for (i in 0 until 4) {
            val a = p[i]
            val b = p[(i + 1) and 3]
            val c = p[(i + 2) and 3]
            val abx = b.x - a.x
            val aby = b.y - a.y
            val bcx = c.x - b.x
            val bcy = c.y - b.y
            val l1 = hypot(abx, aby).coerceAtLeast(1f)
            val l2 = hypot(bcx, bcy).coerceAtLeast(1f)
            lens[i] = l1
            val cosTurn = abs((abx * bcx + aby * bcy) / (l1 * l2))
            anglePenalty += cosTurn
        }
        val orthogonality = (1f - (anglePenalty * 0.25f) / 0.75f).coerceIn(0f, 1f)
        val opp02 = min(lens[0], lens[2]) / max(lens[0], lens[2])
        val opp13 = min(lens[1], lens[3]) / max(lens[1], lens[3])
        val symmetry = (opp02 + opp13) * 0.5f

        val wAvg = (lens[0] + lens[2]) * 0.5f
        val hAvg = (lens[1] + lens[3]) * 0.5f
        val aspect = max(wAvg, hAvg) / min(wAvg, hAvg).coerceAtLeast(1f)
        // ISO A4 aspect (~1.414) in portrait OR landscape scores highest; tapers smoothly for cards/strips.
        val aspectScore = when {
            aspect in 1.18f..1.68f -> 1f - abs(aspect - 1.414f) * 0.18f
            aspect < 1.18f -> (0.84f + (aspect - 1f).coerceAtLeast(0f) * 0.62f).coerceIn(0.84f, 0.96f)
            aspect <= 2.10f -> 0.95f - ((aspect - 1.68f) / 0.42f) * 0.25f
            aspect >= 3.50f -> 0.20f
            else -> 0.70f - ((aspect - 2.10f) / 1.40f) * 0.50f
        }
        return (orthogonality * 0.42f + symmetry * 0.33f + aspectScore * 0.25f).coerceIn(0f, 1f)
    }

    private fun sampleSmooth(ws: Workspace, fx: Float, fy: Float): Float {
        val x = fx.roundToInt().coerceIn(0, ws.w - 1)
        val y = fy.roundToInt().coerceIn(0, ws.h - 1)
        return ws.smooth[y * ws.w + x].toFloat()
    }

    private fun sampleU(ws: Workspace, fx: Float, fy: Float): Float {
        val x = fx.roundToInt().coerceIn(0, ws.w - 1)
        val y = fy.roundToInt().coerceIn(0, ws.h - 1)
        return ws.uSmooth[y * ws.w + x].toFloat()
    }

    private fun sampleV(ws: Workspace, fx: Float, fy: Float): Float {
        val x = fx.roundToInt().coerceIn(0, ws.w - 1)
        val y = fy.roundToInt().coerceIn(0, ws.h - 1)
        return ws.vSmooth[y * ws.w + x].toFloat()
    }

    private fun normalizeLine(a: Float, b: Float, c: Float): Line2D {
        val n = hypot(a, b).coerceAtLeast(1e-6f)
        return Line2D(a / n, b / n, c / n)
    }

    private fun intersectLines(l1: Line2D, l2: Line2D): PointF2? {
        val det = l1.a * l2.b - l2.a * l1.b
        if (abs(det) < 1e-4f) return null
        val x = (l1.b * l2.c - l2.b * l1.c) / det
        val y = (l2.a * l1.c - l1.a * l2.c) / det
        if (!x.isFinite() || !y.isFinite()) return null
        return PointF2(x, y)
    }
}
