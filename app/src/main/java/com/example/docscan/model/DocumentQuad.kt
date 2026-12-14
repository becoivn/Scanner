package com.example.docscan.model

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** 2D floating-point coordinate in image space (+x right, +y down). */
data class PointF2(val x: Float, val y: Float)

/** Quality scores [0f..1f] for each of the four sides (top, right, bottom, left). */
data class SideScores(
    val top: Float,
    val right: Float,
    val bottom: Float,
    val left: Float
) {
    fun minScore(): Float = min(min(top, right), min(bottom, left))
    fun average(): Float = (top + right + bottom + left) * 0.25f
    fun strongSidesCount(threshold: Float = 0.42f): Int {
        var count = 0
        if (top >= threshold) count++
        if (right >= threshold) count++
        if (bottom >= threshold) count++
        if (left >= threshold) count++
        return count
    }
}

/** Corner order: top-left, top-right, bottom-right, bottom-left (clockwise in image space). */
data class DocumentQuad(
    val tl: PointF2,
    val tr: PointF2,
    val br: PointF2,
    val bl: PointF2,
    val confidence: Float = 0f,
    val sideScores: SideScores? = null
) {
    fun points(): List<PointF2> = listOf(tl, tr, br, bl)

    /** Signed Shoelace area: positive when vertices are clockwise in image coordinates (+y down). */
    fun signedArea(): Float {
        val p = points()
        var sum = 0f
        for (i in 0 until 4) {
            val a = p[i]
            val b = p[(i + 1) and 3]
            sum += a.x * b.y - b.x * a.y
        }
        return sum * 0.5f
    }

    fun area(): Float = abs(signedArea())

    /**
     * Reorders the four vertices into canonical clockwise order (tl, tr, br, bl)
     * around their centroid so temporal blending never twists across diagonals.
     */
    fun normalizedOrder(): DocumentQuad {
        val pts = points()
        val cx = (pts[0].x + pts[1].x + pts[2].x + pts[3].x) * 0.25f
        val cy = (pts[0].y + pts[1].y + pts[2].y + pts[3].y) * 0.25f
        // Sort clockwise in image space (+y down): ascending atan2(dy, dx).
        val sorted = pts.sortedBy { atan2((it.y - cy).toDouble(), (it.x - cx).toDouble()) }
        // Rotate cyclic list so index 0 is closest to top-left (min x + y).
        var bestIdx = 0
        var bestSum = Float.POSITIVE_INFINITY
        for (i in sorted.indices) {
            val s = sorted[i].x + sorted[i].y
            if (s < bestSum) {
                bestSum = s
                bestIdx = i
            }
        }
        return DocumentQuad(
            tl = sorted[bestIdx],
            tr = sorted[(bestIdx + 1) and 3],
            br = sorted[(bestIdx + 2) and 3],
            bl = sorted[(bestIdx + 3) and 3],
            confidence = confidence,
            sideScores = sideScores
        )
    }

    /**
     * Validates area, centroid bounds, strict convexity, edge lengths, and interior angles.
     * Allows a small margin outside the frame so slightly clipped document corners remain valid.
     */
    fun isValid(
        width: Int,
        height: Int,
        allowMarginFraction: Float = 0.08f,
        minAreaRatio: Float = 0.035f,
        maxAreaRatio: Float = 0.96f
    ): Boolean {
        if (width <= 0 || height <= 0) return false
        val frameArea = width.toFloat() * height.toFloat()
        val a = area()
        if (a < frameArea * minAreaRatio || a > frameArea * maxAreaRatio) return false

        val p = points()
        val cx = (p[0].x + p[1].x + p[2].x + p[3].x) * 0.25f
        val cy = (p[0].y + p[1].y + p[2].y + p[3].y) * 0.25f
        if (cx !in 0f..width.toFloat() || cy !in 0f..height.toFloat()) return false

        val margin = max(width, height) * allowMarginFraction
        if (p.any { it.x < -margin || it.x > width + margin || it.y < -margin || it.y > height + margin }) {
            return false
        }

        // Strict convexity: all consecutive cross products must share the same sign.
        var pos = 0
        var neg = 0
        val minEdge = min(width, height) * 0.08f
        val edgeLens = FloatArray(4)
        for (i in 0 until 4) {
            val a0 = p[i]
            val b = p[(i + 1) and 3]
            val c = p[(i + 2) and 3]
            val abx = b.x - a0.x
            val aby = b.y - a0.y
            val bcx = c.x - b.x
            val bcy = c.y - b.y

            val len = hypot(abx, aby)
            if (len < minEdge) return false
            edgeLens[i] = len

            val cross = abx * bcy - aby * bcx
            if (cross > 1f) pos++ else if (cross < -1f) neg++ else return false

            // Interior angle check: reject sharp spikes (< ~30 deg) or near-flat turns (> ~150 deg).
            val lenBc = hypot(bcx, bcy)
            if (lenBc < minEdge) return false
            val cosTurn = (abx * bcx + aby * bcy) / (len * lenBc)
            if (abs(cosTurn) > 0.87f) return false
        }
        if (pos != 4 && neg != 4) return false

        // Opposite edges should not collapse to an extreme sliver.
        val ratio02 = min(edgeLens[0], edgeLens[2]) / max(edgeLens[0], edgeLens[2])
        val ratio13 = min(edgeLens[1], edgeLens[3]) / max(edgeLens[1], edgeLens[3])
        return ratio02 >= 0.28f && ratio13 >= 0.28f
    }

    fun maxCornerDistance(other: DocumentQuad): Float =
        max(
            max(hypot(tl.x - other.tl.x, tl.y - other.tl.y), hypot(tr.x - other.tr.x, tr.y - other.tr.y)),
            max(hypot(br.x - other.br.x, br.y - other.br.y), hypot(bl.x - other.bl.x, bl.y - other.bl.y))
        )
}
