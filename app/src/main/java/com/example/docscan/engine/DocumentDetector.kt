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
 * Pure Kotlin document detector v0.2 operating on the Y (luma) plane of YUV_420_888 frames.
 *
 * Pipeline:
 * 1. Box-filtered downsampling + 3x3 Gaussian smoothing into reusable buffers (zero per-frame array churn).
 * 2. Oriented Sobel gradient (gx, gy, mag) + 4-direction Non-Maximum Suppression (NMS).
 * 3. Global histogram + local tile adaptive dual-thresholding with 8-neighbor hysteresis.
 * 4. Multi-strategy quad proposal:
 *    - Strategy A: Connected edge components -> convex hull -> rotation-invariant 4-corner reduction.
 *    - Strategy B: Dominant orthogonal edge orientation clustering + normal projection peaks.
 *    - Strategy C: Multi-seed center-outward ray cast boundary proposal for broken/occluded edges.
 * 5. Per-side RANSAC line fitting (using gradient orientation filtering) + line intersection.
 * 6. Sobel edge snapping along side normals + per-side & border-dissimilarity candidate scoring.
 */
class DocumentDetector(
    private val maxSide: Int = 320,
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

    /** Reusable primitive arrays allocated only when working dimensions change. */
    private class Workspace(val w: Int, val h: Int) {
        val n = w * h
        val gray = IntArray(n)
        val smooth = IntArray(n)
        val gx = IntArray(n)
        val gy = IntArray(n)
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
        val angleHist = FloatArray(36) // 5-degree bins across [0, 180)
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
        pixelStride: Int = 1
    ): Result? {
        if (width < 32 || height < 32 || y.isEmpty()) return null
        val requiredLast = (height - 1) * rowStride + (width - 1) * pixelStride
        if (requiredLast >= y.size || rowStride < width * pixelStride) return null

        val scale = min(1f, maxSide.toFloat() / max(width, height))
        val w = max(32, (width * scale).roundToInt())
        val h = max(32, (height * scale).roundToInt())
        val ws = obtainWorkspace(w, h)

        downsampleBox(y, width, height, rowStride, pixelStride, ws, scale)
        gaussianSmooth3x3(ws)
        computeSobelAndNms(ws)
        val (globalLow, globalHigh) = buildAdaptiveEdges(ws)

        val candidates = ArrayList<DocumentQuad>(12)

        // Strategy A: Connected components + rotation-invariant 4-vertex hull simplification.
        collectComponentCandidates(ws, candidates)

        // Strategy B: Dominant orthogonal gradient orientation clustering (resilient to broken outlines).
        collectOrientationCandidates(ws, globalLow, candidates)

        // Strategy C: Center-outward ray casting (fallback for occluded/clipped documents).
        if (candidates.size < 3) {
            collectCenterRayCandidates(ws, globalLow, candidates)
        }

        if (candidates.isEmpty()) return null

        var bestQuad: DocumentQuad? = null
        var bestScore = 0f
        val deduped = deduplicateProposals(candidates, min(w, h) * 0.08f)
            .sortedByDescending { it.area() }
            .take(7)

        for (proposal in deduped) {
            val ransacQuad = fitQuadByRansacSides(proposal, ws, globalLow) ?: proposal
            val snappedQuad = snapQuadToSobelEdges(ransacQuad, ws, globalLow)
            val normalized = snappedQuad.normalizedOrder()
            if (!normalized.isValid(w, h)) continue

            val scored = scoreQuadCandidate(normalized, ws, globalLow, globalHigh) ?: continue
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

    /** Box-filtered downsampling reduces high-frequency text and surface-grain aliasing. */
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

    /** 3x3 Gaussian blur [1 2 1; 2 4 2; 1 2 1] / 16 to suppress sensor noise before Sobel. */
    private fun gaussianSmooth3x3(ws: Workspace) {
        val w = ws.w
        val h = ws.h
        val src = ws.gray
        val dst = ws.smooth
        // Copy border rows/cols directly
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

    /** Computes Sobel gx, gy, magnitude and 4-direction Non-Maximum Suppression (NMS). */
    private fun computeSobelAndNms(ws: Workspace) {
        val w = ws.w
        val h = ws.h
        val g = ws.smooth
        val gxArr = ws.gx
        val gyArr = ws.gy
        val magArr = ws.mag
        val nmsArr = ws.nms

        java.util.Arrays.fill(magArr, 0f)
        java.util.Arrays.fill(nmsArr, 0f)
        java.util.Arrays.fill(gxArr, 0)
        java.util.Arrays.fill(gyArr, 0)

        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val i = row + x
                val gx = -g[i - w - 1] + g[i - w + 1] - 2 * g[i - 1] + 2 * g[i + 1] - g[i + w - 1] + g[i + w + 1]
                val gy = -g[i - w - 1] - 2 * g[i - w] - g[i - w + 1] + g[i + w - 1] + 2 * g[i + w] + g[i + w + 1]
                gxArr[i] = gx
                gyArr[i] = gy
                magArr[i] = hypot(gx.toFloat(), gy.toFloat())
            }
        }

        // 4-direction NMS without atan2: compare |gx| vs |gy| with tan(22.5°) ≈ 0.4142 (5/12)
        for (y in 2 until h - 2) {
            val row = y * w
            for (x in 2 until w - 2) {
                val i = row + x
                val m = magArr[i]
                if (m <= 10f) continue
                val ax = abs(gxArr[i])
                val ay = abs(gyArr[i])
                val isMax = if (ax * 5 >= ay * 12) {
                    // Horizontal gradient -> vertical edge
                    m >= magArr[i - 1] && m >= magArr[i + 1]
                } else if (ay * 5 >= ax * 12) {
                    // Vertical gradient -> horizontal edge
                    m >= magArr[i - w] && m >= magArr[i + w]
                } else if ((gxArr[i] xor gyArr[i]) >= 0) {
                    // +45 deg gradient -> compare along (-1,-1) and (+1,+1)
                    m >= magArr[i - w - 1] && m >= magArr[i + w + 1]
                } else {
                    // -45 deg gradient -> compare along (+1,-1) and (-1,+1)
                    m >= magArr[i - w + 1] && m >= magArr[i + w - 1]
                }
                if (isMax) nmsArr[i] = m
            }
        }
    }

    /**
     * Computes adaptive global + local-tile thresholds from a 256-bin histogram (zero allocations)
     * and applies hysteresis linking to preserve weak segments attached to strong edges.
     */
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
            36f
        } else {
            // Take upper quantile among NMS ridges (top ~28% of thinned ridge pixels)
            val target = (nonZero * 0.72f).toInt()
            var acc = 0
            var binIdx = 255
            for (b in 0..255) {
                acc += hist[b]
                if (acc >= target) {
                    binIdx = b
                    break
                }
            }
            (binIdx * 4f).coerceIn(28f, 125f)
        }
        val globalLow = (globalHigh * 0.48f).coerceAtLeast(14f)

        // 4x4 local tile adaptation so shadowed edges still survive alongside bright edges.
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
                val localHigh = (0.65f * globalHigh + 0.35f * (tileMean * 1.15f)).coerceIn(24f, 130f)
                val localLow = (localHigh * 0.48f).coerceAtLeast(13f)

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

        // Hysteresis BFS from strong (2) pixels into connected weak (1) pixels using primitive queue.
        val q = ws.queue
        var head = 0
        var tail = 0
        for (i in 0 until ws.n) {
            if (edgeState[i] == 2.toByte()) {
                q[tail++] = i
            }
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

                // 2-pixel neighborhood bridges tiny 1px breaks at corners without blobbing adjacent text.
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

            // Rotation-invariant quad extraction by iteratively collapsing smallest-area hull vertices.
            simplifyHullToQuad(compX, compY, ws.hullIdx, hullSize)?.let { quad ->
                val norm = quad.normalizedOrder()
                if (norm.isValid(w, h)) out.add(norm)
            }
        }
    }

    /** Monotone chain convex hull over primitive coordinate arrays; writes indices into hullIdx. */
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

    /**
     * Reduces a convex polygon to 4 corners by iteratively removing the vertex whose removal
     * causes the smallest area loss. This works cleanly at any rotation angle (including 45°).
     */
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
     * Strategy B: Finds dominant orientation peaks from NMS edge gradients, projects aligned
     * edge pixels along the two near-orthogonal normals, and pairs outer projection peaks
     * into 4 candidate lines. Recovers documents even when 1 edge is broken or occluded.
     */
    private fun collectOrientationCandidates(
        ws: Workspace,
        globalLow: Float,
        out: MutableList<DocumentQuad>
    ) {
        val w = ws.w
        val h = ws.h
        val angleHist = ws.angleHist
        java.util.Arrays.fill(angleHist, 0f)

        for (y in 2 until h - 2) {
            val row = y * w
            for (x in 2 until w - 2) {
                val i = row + x
                if (ws.edgeState[i] != 2.toByte()) continue
                val m = ws.nms[i]
                if (m < globalLow) continue
                // Edge tangent angle in [0, 180)
                var deg = Math.toDegrees(atan2(ws.gx[i].toDouble(), -ws.gy[i].toDouble())).toFloat()
                if (deg < 0f) deg += 180f
                if (deg >= 180f) deg -= 180f
                val bin = (deg / 5f).toInt().coerceIn(0, 35)
                angleHist[bin] += m
            }
        }

        // Smooth circular histogram slightly and pick top 2 primary orientation peaks
        val smoothHist = FloatArray(36) { b ->
            angleHist[(b + 35) % 36] * 0.25f + angleHist[b] * 0.5f + angleHist[(b + 1) % 36] * 0.25f
        }
        var peak1 = 0
        for (b in 1 until 36) if (smoothHist[b] > smoothHist[peak1]) peak1 = b
        if (smoothHist[peak1] <= 0f) return

        // Find strongest near-orthogonal partner within [65°, 115°] of peak1
        var peak2 = -1
        var bestPartner = 0f
        for (b in 0 until 36) {
            val diffBins = min(abs(b - peak1), 36 - abs(b - peak1))
            if (diffBins in 13..23 && smoothHist[b] > bestPartner) {
                bestPartner = smoothHist[b]
                peak2 = b
            }
        }
        if (peak2 < 0) return

        val theta1 = (peak1 * 5f + 2.5f) * (PI.toFloat() / 180f)
        val theta2 = (peak2 * 5f + 2.5f) * (PI.toFloat() / 180f)

        val lines1 = extractParallelLinePair(ws, theta1, globalLow)
        val lines2 = extractParallelLinePair(ws, theta2, globalLow)
        if (lines1 == null || lines2 == null) return

        val (lTop, lBot) = lines1
        val (lLeft, lRight) = lines2
        val p0 = intersectLines(lTop, lLeft) ?: return
        val p1 = intersectLines(lTop, lRight) ?: return
        val p2 = intersectLines(lBot, lRight) ?: return
        val p3 = intersectLines(lBot, lLeft) ?: return

        val quad = DocumentQuad(p0, p1, p2, p3).normalizedOrder()
        if (quad.isValid(w, h)) {
            out.add(quad)
        }
    }

    /**
     * Projects strong edge points aligned with tangent angle [theta] onto its normal vector,
     * finds two well-separated peak clusters on opposite sides, and fits a weighted line to each.
     */
    private fun extractParallelLinePair(
        ws: Workspace,
        theta: Float,
        minMag: Float
    ): Pair<Line2D, Line2D>? {
        val w = ws.w
        val h = ws.h
        // Normal vector perpendicular to edge tangent theta
        val nx = -sin(theta)
        val ny = cos(theta)
        val maxProj = hypot(w.toFloat(), h.toFloat())
        val bins = 96
        val projHist = FloatArray(bins)

        for (y in 2 until h - 2 step 1) {
            val row = y * w
            for (x in 2 until w - 2 step 1) {
                val i = row + x
                if (ws.edgeState[i] != 2.toByte()) continue
                val m = ws.mag[i]
                if (m < minMag) continue
                // Gradient must align with normal (nx, ny) within ~26 degrees
                val dot = abs(ws.gx[i] * nx + ws.gy[i] * ny) / m
                if (dot < 0.89f) continue
                val d = x * nx + y * ny
                val bin = (((d + maxProj) / (2f * maxProj)) * (bins - 1)).toInt().coerceIn(0, bins - 1)
                projHist[bin] += m
            }
        }

        // Find strongest peak, then second strongest peak separated by at least 14% of min(w, h)
        var b1 = 0
        for (b in 1 until bins) if (projHist[b] > projHist[b1]) b1 = b
        if (projHist[b1] <= 0f) return null

        val minSepBins = max(6, ((min(w, h) * 0.14f) / (2f * maxProj) * bins).toInt())
        var b2 = -1
        var v2 = 0f
        for (b in 0 until bins) {
            if (abs(b - b1) >= minSepBins && projHist[b] > v2) {
                v2 = projHist[b]
                b2 = b
            }
        }
        if (b2 < 0 || v2 < projHist[b1] * 0.22f) return null

        val d1 = (b1.toFloat() / (bins - 1)) * (2f * maxProj) - maxProj
        val d2 = (b2.toFloat() / (bins - 1)) * (2f * maxProj) - maxProj
        val band = max(6f, maxProj * 0.03f)

        val l1 = fitLineNearProjection(ws, nx, ny, d1, band, minMag) ?: Line2D(nx, ny, -d1)
        val l2 = fitLineNearProjection(ws, nx, ny, d2, band, minMag) ?: Line2D(nx, ny, -d2)
        return l1 to l2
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
        for (y in 2 until h - 2) {
            val row = y * w
            for (x in 2 until w - 2) {
                val i = row + x
                if (ws.edgeState[i] != 2.toByte()) continue
                val m = ws.mag[i]
                if (m < minMag) continue
                val dot = abs(ws.gx[i] * nx + ws.gy[i] * ny) / m
                if (dot < 0.85f) continue
                val d = x * nx + y * ny
                if (abs(d - targetD) <= band) {
                    pts.add(Pt(x.toFloat(), y.toFloat(), m))
                }
            }
        }
        return if (pts.size >= 8) fitWeightedLineRansac(pts, null) else null
    }

    /**
     * Strategy C: Casts rays outward from interior seeds to find boundary edges where local
     * inner-vs-outer luma shifts cleanly, then builds a convex hull -> 4-corner quad.
     */
    private fun collectCenterRayCandidates(
        ws: Workspace,
        globalLow: Float,
        out: MutableList<DocumentQuad>
    ) {
        val w = ws.w
        val h = ws.h
        val seeds = arrayOf(
            0.50f to 0.50f,
            0.38f to 0.50f,
            0.62f to 0.50f
        )
        val rayCount = 64
        val xs = IntArray(rayCount)
        val ys = IntArray(rayCount)
        val hullIdx = IntArray(rayCount)

        for ((sxFrac, syFrac) in seeds) {
            val sx = w * sxFrac
            val sy = h * syFrac
            val seedLuma = sampleSmooth(ws, sx, sy)
            var hitCount = 0

            for (r in 0 until rayCount) {
                val angle = (r.toFloat() / rayCount) * (2f * PI.toFloat())
                val dx = cos(angle)
                val dy = sin(angle)
                val maxDist = hypot(w.toFloat(), h.toFloat()) * 0.75f

                var bestX = -1
                var bestY = -1
                var bestScore = 0f
                var step = 12f
                while (step < maxDist) {
                    val px = (sx + dx * step).roundToInt()
                    val py = (sy + dy * step).roundToInt()
                    if (px !in 3 until w - 3 || py !in 3 until h - 3) break

                    val idx = py * w + px
                    val m = ws.mag[idx]
                    if (m >= globalLow) {
                        val align = abs(ws.gx[idx] * dx + ws.gy[idx] * dy) / m
                        if (align >= 0.72f) {
                            val innerLuma = sampleSmooth(ws, px - dx * 5f, py - dy * 5f)
                            val outerLuma = sampleSmooth(ws, px + dx * 5f, py + dy * 5f)
                            val contrast = abs(innerLuma - outerLuma)
                            val matchesSeed = abs(innerLuma - seedLuma) < 42f
                            if (contrast >= 14f && matchesSeed) {
                                val score = m + contrast * 2f
                                if (score > bestScore) {
                                    bestScore = score
                                    bestX = px
                                    bestY = py
                                }
                            }
                        }
                    }
                    step += 1.5f
                }

                if (bestX >= 0) {
                    xs[hitCount] = bestX
                    ys[hitCount] = bestY
                    hitCount++
                }
            }

            if (hitCount >= 16) {
                val hullSize = convexHullPrimitive(xs, ys, hitCount, hullIdx, ws.order)
                simplifyHullToQuad(xs, ys, hullIdx, hullSize)?.let { q ->
                    val norm = q.normalizedOrder()
                    if (norm.isValid(w, h)) out.add(norm)
                }
            }
        }
    }

    /** Deduplicates similar quad proposals so RANSAC only runs on distinct candidates. */
    private fun deduplicateProposals(
        proposals: List<DocumentQuad>,
        distThreshold: Float
    ): List<DocumentQuad> {
        val unique = ArrayList<DocumentQuad>(proposals.size)
        for (cand in proposals) {
            val exists = unique.any { it.maxCornerDistance(cand) < distThreshold }
            if (!exists) unique.add(cand)
        }
        return unique
    }

    /**
     * Fits four straight lines via RANSAC on gradient-aligned edge points near each proposed side,
     * then intersects adjacent lines to recover crisp perspective corners.
     */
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

            val corridor = max(5f, len * 0.08f).coerceAtMost(14f)
            val ext = len * 0.14f
            val minX = (min(a.x, b.x) - corridor - ext).toInt().coerceIn(2, w - 3)
            val maxX = (max(a.x, b.x) + corridor + ext).toInt().coerceIn(2, w - 3)
            val minY = (min(a.y, b.y) - corridor - ext).toInt().coerceIn(2, h - 3)
            val maxY = (max(a.y, b.y) + corridor + ext).toInt().coerceIn(2, h - 3)

            val sidePts = ArrayList<Pt>(64)
            for (y in minY..maxY) {
                val row = y * w
                for (x in minX..maxX) {
                    val idx = row + x
                    val m = ws.mag[idx]
                    if (m < minMag * 0.85f) continue
                    val vx = x - a.x
                    val vy = y - a.y
                    val along = vx * ux + vy * uy
                    if (along < -ext || along > len + ext) continue
                    val perp = abs(vx * nx + vy * ny)
                    if (perp > corridor) continue

                    // Gradient vector must align with side normal (suppresses crossing text lines)
                    val align = abs(ws.gx[idx] * nx + ws.gy[idx] * ny) / m
                    if (align >= 0.72f) {
                        sidePts.add(Pt(x.toFloat(), y.toFloat(), m))
                    }
                }
            }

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

    /**
     * Weighted 2-point RANSAC + orthogonal total-least-squares refinement on inliers.
     * If [guide] is provided, rejects candidate lines deviating > 24 degrees from the guide normal.
     */
    private fun fitWeightedLineRansac(pts: List<Pt>, guide: Line2D?): Line2D? {
        val count = pts.size
        if (count < 2) return null

        var bestLine: Line2D? = null
        var bestScore = -1f
        val inlierDist = 1.9f
        val iterations = min(32, count * (count - 1) / 2)

        // Deterministic pair sampling via stride coprime with count for reproducible behavior.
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
            if (guide != null) {
                val cosDiff = abs(a * guide.a + b * guide.b)
                if (cosDiff < 0.91f) continue // > ~24 deg deviation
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

    /** Refines a line by weighted 2x2 covariance eigenvector (orthogonal regression) on its inliers. */
    private fun refineLineTotalLeastSquares(
        pts: List<Pt>,
        coarse: Line2D,
        threshold: Float
    ): Line2D? {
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
        // Principal direction angle phi = 0.5 * atan2(2*sxy, sxx - syy)
        val phi = 0.5 * atan2((2f * sxy).toDouble(), (sxx - syy).toDouble())
        val nx = -sin(phi).toFloat()
        val ny = cos(phi).toFloat()
        val c = -(nx * meanX + ny * meanY)
        return Line2D(nx, ny, c)
    }

    /**
     * Snaps each side of the quad onto the strongest local Sobel gradient ridge along its normal
     * using median shift estimation to resist partial finger/shadow occlusions.
     */
    private fun snapQuadToSobelEdges(
        quad: DocumentQuad,
        ws: Workspace,
        minMag: Float
    ): DocumentQuad {
        val pts = quad.points()
        val snappedLines = arrayOfNulls<Line2D>(4)
        val stations = 22
        val searchRadius = 4
        val shifts = FloatArray(stations)

        for (side in 0 until 4) {
            val a = pts[side]
            val b = pts[(side + 1) and 3]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len = hypot(dx, dy)
            val nx = -dy / len
            val ny = dx / len

            var validCount = 0
            for (s in 0 until stations) {
                val t = 0.08f + (s.toFloat() / (stations - 1)) * 0.84f
                val bx = a.x + dx * t
                val by = a.y + dy * t

                var bestOffset = 0f
                var bestMag = minMag * 0.75f
                for (step in -searchRadius * 2..searchRadius * 2) {
                    val off = step * 0.5f
                    val sx = (bx + nx * off).roundToInt()
                    val sy = (by + ny * off).roundToInt()
                    if (sx !in 2 until ws.w - 2 || sy !in 2 until ws.h - 2) continue
                    val idx = sy * ws.w + sx
                    val m = ws.mag[idx]
                    if (m <= bestMag) continue
                    val align = abs(ws.gx[idx] * nx + ws.gy[idx] * ny) / m
                    if (align >= 0.75f) {
                        bestMag = m
                        bestOffset = off
                    }
                }
                if (bestMag > minMag * 0.75f) {
                    shifts[validCount++] = bestOffset
                }
            }

            val medianShift = if (validCount >= 5) {
                shifts.sort(0, validCount)
                shifts[validCount / 2]
            } else {
                0f
            }
            val sa = PointF2(a.x + nx * medianShift, a.y + ny * medianShift)
            snappedLines[side] = normalizeLine(nx, ny, -(sa.x * nx + sa.y * ny))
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

    /**
     * Evaluates each side individually (gradient continuity, directional alignment, polarity
     * consistency, and inner-vs-outer luma border dissimilarity) plus global geometry.
     */
    private fun scoreQuadCandidate(
        quad: DocumentQuad,
        ws: Workspace,
        globalLow: Float,
        globalHigh: Float
    ): DocumentQuad? {
        val pts = quad.points()
        val w = ws.w
        val h = ws.h

        val sideScores = FloatArray(4)
        var sumPolarityConsistency = 0f
        var sumContinuity = 0f
        var sumBorderDiff = 0f
        var overallInsideMinusOutside = 0f
        val sideSignedDiffs = FloatArray(4)

        val stations = 26
        val magScale = max(140f, globalHigh * 2.8f)
        val innerSamples = FloatArray(4 * stations)
        val diffSamples = FloatArray(4 * stations)
        var innerSampleCount = 0
        var diffSampleCount = 0
        var marginEdgeHits = 0
        var marginTotalSamples = 0

        for (side in 0 until 4) {
            val a = pts[side]
            val b = pts[(side + 1) and 3]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len = hypot(dx, dy).coerceAtLeast(1f)
            // Clockwise ordering in image space guarantees (-dy/len, dx/len) points INWARD.
            val inX = -dy / len
            val inY = dx / len

            var activeStations = 0
            var posGrad = 0
            var negGrad = 0
            var magAcc = 0f
            var diffAcc = 0f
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
                    if (align >= 0.72f && m * align > bestAlignedMag) {
                        bestAlignedMag = m * align
                        bestSignedDot = signedDot
                    }
                }

                if (bestAlignedMag >= globalLow * 0.80f) {
                    activeStations++
                    if (bestSignedDot >= 0f) posGrad++ else negGrad++
                    magAcc += (bestAlignedMag / magScale).coerceIn(0f, 1f)
                }

                // Sample border dissimilarity at 4px and 7px inside vs outside the boundary
                val inX1 = px + inX * 4f
                val inY1 = py + inY * 4f
                val outX1 = px - inX * 4f
                val outY1 = py - inY * 4f
                if (inX1 in 1f..(w - 2f) && inY1 in 1f..(h - 2f) &&
                    outX1 in 1f..(w - 2f) && outY1 in 1f..(h - 2f)
                ) {
                    val inner = 0.5f * (sampleSmooth(ws, inX1, inY1) +
                        sampleSmooth(ws, px + inX * 7f, py + inY * 7f))
                    val outer = 0.5f * (sampleSmooth(ws, outX1, outY1) +
                        sampleSmooth(ws, px - inX * 7f, py - inY * 7f))
                    val d = inner - outer
                    diffAcc += d
                    diffStations++
                    innerSamples[innerSampleCount++] = inner
                    diffSamples[diffSampleCount++] = d
                }

                // Check inner rim clutter (7px..12px inside edge) using raw Sobel magnitude
                for (dMargin in 7..12 step 2) {
                    val mx = (px + inX * dMargin).roundToInt()
                    val my = (py + inY * dMargin).roundToInt()
                    if (mx in 2 until w - 2 && my in 2 until h - 2) {
                        marginTotalSamples++
                        if (ws.mag[my * w + mx] >= globalHigh) {
                            marginEdgeHits++
                        }
                    }
                }
            }

            val continuity = activeStations.toFloat() / stations
            val polarityConsistency = if (activeStations == 0) {
                0f
            } else {
                max(posGrad, negGrad).toFloat() / activeStations
            }
            val meanStrength = (magAcc / stations).coerceIn(0f, 1f)
            val meanDiff = if (diffStations > 0) diffAcc / diffStations else 0f
            sideSignedDiffs[side] = meanDiff
            overallInsideMinusOutside += meanDiff
            val borderDiffScore = (abs(meanDiff) / 36f).coerceIn(0f, 1f)

            sideScores[side] = (
                continuity * 0.42f +
                    polarityConsistency * 0.23f +
                    meanStrength * 0.20f +
                    borderDiffScore * 0.15f
                ).coerceIn(0f, 1f)

            sumContinuity += continuity
            sumPolarityConsistency += polarityConsistency
            sumBorderDiff += borderDiffScore
        }

        val scoresObj = SideScores(sideScores[0], sideScores[1], sideScores[2], sideScores[3])
        val avgContinuity = sumContinuity * 0.25f
        val avgPolarity = sumPolarityConsistency * 0.25f
        val avgBorderDiff = sumBorderDiff * 0.25f

        // Hard anti-hallucination gates: reject striped tables, keyboards, and random texture.
        if (avgContinuity < 0.34f) return null
        if (avgPolarity < 0.58f) return null
        if (scoresObj.strongSidesCount(0.40f) < 3) return null
        if (scoresObj.minScore() < 0.18f) return null

        // Real documents differ in brightness from the surface they rest on (rejects uniform tile grout lines).
        val meanAbsSideDiff = (abs(sideSignedDiffs[0]) + abs(sideSignedDiffs[1]) +
            abs(sideSignedDiffs[2]) + abs(sideSignedDiffs[3])) * 0.25f
        if (meanAbsSideDiff < 9f) return null

        // If border contrast is measurable, sides must share consistent inside-vs-outside polarity.
        if (abs(overallInsideMinusOutside) > 20f) {
            val expectedSign = if (overallInsideMinusOutside > 0f) 1f else -1f
            var matchingContrastSides = 0
            for (d in sideSignedDiffs) {
                if (d * expectedSign > -4f) matchingContrastSides++
            }
            if (matchingContrastSides < 3) return null
        }

        // Check rim contrast consistency & margin clutter (rejects keyboards / checkerboard textures).
        if (diffSampleCount >= 16) {
            val expectedSign = if (overallInsideMinusOutside >= 0f) 1f else -1f
            var consistentRim = 0
            for (k in 0 until diffSampleCount) {
                if (diffSamples[k] * expectedSign >= 5f) consistentRim++
            }
            val rimConsistency = consistentRim.toFloat() / diffSampleCount
            if (rimConsistency < 0.48f) return null
        }

        val marginClutter = if (marginTotalSamples > 0) {
            marginEdgeHits.toFloat() / marginTotalSamples
        } else {
            0f
        }
        // Dense grid/keyboard borders have strong repeating edges throughout the inner rim.
        if (marginClutter > 0.28f) return null

        // Check interior 10x10 grid for dense 2D checkerboard/keyboard structure
        var interiorStrong = 0
        var interiorSamples = 0
        var sumGx = 0f
        var sumGy = 0f
        for (gy in 1..10) {
            val ty = gy / 11f
            val lx = quad.tl.x + (quad.bl.x - quad.tl.x) * ty
            val ly = quad.tl.y + (quad.bl.y - quad.tl.y) * ty
            val rx = quad.tr.x + (quad.br.x - quad.tr.x) * ty
            val ry = quad.tr.y + (quad.br.y - quad.tr.y) * ty
            for (gx in 1..10) {
                val tx = gx / 11f
                val sx = (lx + (rx - lx) * tx).roundToInt()
                val sy = (ly + (ry - ly) * tx).roundToInt()
                if (sx in 2 until w - 2 && sy in 2 until h - 2) {
                    val idx = sy * w + sx
                    interiorSamples++
                    if (ws.mag[idx] >= globalHigh) {
                        interiorStrong++
                    }
                    sumGx += abs(ws.gx[idx]).toFloat()
                    sumGy += abs(ws.gy[idx]).toFloat()
                }
            }
        }
        val interiorEdgeDensity = if (interiorSamples > 0) interiorStrong.toFloat() / interiorSamples else 0f
        val dirBalance = if (max(sumGx, sumGy) > 1f) min(sumGx, sumGy) / max(sumGx, sumGy) else 0f
        if (interiorEdgeDensity > 0.24f && dirBalance > 0.65f) return null

        val innerUniformityBonus = if (innerSampleCount >= 16) {
            innerSamples.sort(0, innerSampleCount)
            val medianInner = innerSamples[innerSampleCount / 2]
            var madSum = 0f
            for (k in 0 until innerSampleCount) {
                madSum += abs(innerSamples[k] - medianInner)
            }
            val mad = madSum / innerSampleCount
            (1f - (mad / 45f)).coerceIn(0f, 1f)
        } else {
            0.5f
        }

        val geometryScore = computeGeometryScore(quad)
        val areaRatio = quad.area() / (w.toFloat() * h.toFloat())
        val areaScore = when {
            areaRatio < 0.10f -> (areaRatio / 0.10f) * 0.7f
            areaRatio > 0.85f -> ((1f - areaRatio) / 0.15f).coerceIn(0.4f, 1f)
            else -> 0.7f + 0.3f * ((areaRatio - 0.10f) / 0.75f)
        }.coerceIn(0f, 1f)

        val totalScore = (
            scoresObj.average() * 0.43f +
                scoresObj.minScore() * 0.17f +
                avgBorderDiff * 0.14f +
                geometryScore * 0.12f +
                innerUniformityBonus * 0.07f +
                areaScore * 0.07f
            ).coerceIn(0f, 1f)

        return quad.copy(confidence = totalScore, sideScores = scoresObj)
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
            anglePenalty += cosTurn // 0 when 90 degrees
        }
        val orthogonality = (1f - (anglePenalty * 0.25f) / 0.75f).coerceIn(0f, 1f)
        val opp02 = min(lens[0], lens[2]) / max(lens[0], lens[2])
        val opp13 = min(lens[1], lens[3]) / max(lens[1], lens[3])
        val symmetry = (opp02 + opp13) * 0.5f

        val wAvg = (lens[0] + lens[2]) * 0.5f
        val hAvg = (lens[1] + lens[3]) * 0.5f
        val aspect = max(wAvg, hAvg) / min(wAvg, hAvg).coerceAtLeast(1f)
        // Standard sheets (A4 ~ 1.41, Letter ~ 1.29, cards ~ 1.58) score high; extreme 1:5 strips score low.
        val aspectScore = when {
            aspect <= 1.85f -> 1f
            aspect >= 3.5f -> 0.2f
            else -> 1f - ((aspect - 1.85f) / 1.65f) * 0.8f
        }
        return (orthogonality * 0.45f + symmetry * 0.35f + aspectScore * 0.20f).coerceIn(0f, 1f)
    }

    private fun sampleSmooth(ws: Workspace, fx: Float, fy: Float): Float {
        val x = fx.roundToInt().coerceIn(0, ws.w - 1)
        val y = fy.roundToInt().coerceIn(0, ws.h - 1)
        return ws.smooth[y * ws.w + x].toFloat()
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
