package com.example.docscan.model

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin geometric evaluation helpers for V0.4 accuracy benchmarking:
 * - Sutherland-Hodgman convex polygon intersection for exact IoU.
 * - Mean and max corner localization error.
 */
object QuadMetrics {

    fun meanCornerError(expected: DocumentQuad, actual: DocumentQuad): Float {
        val e = expected.normalizedOrder().points()
        val a = actual.normalizedOrder().points()
        var sum = 0f
        for (i in 0 until 4) {
            sum += hypot(e[i].x - a[i].x, e[i].y - a[i].y)
        }
        return sum * 0.25f
    }

    fun maxCornerError(expected: DocumentQuad, actual: DocumentQuad): Float {
        val e = expected.normalizedOrder().points()
        val a = actual.normalizedOrder().points()
        var best = 0f
        for (i in 0 until 4) {
            best = max(best, hypot(e[i].x - a[i].x, e[i].y - a[i].y))
        }
        return best
    }

    /** Exact Intersection-over-Union (IoU) of two convex quads via Sutherland-Hodgman clipping. */
    fun iou(a: DocumentQuad, b: DocumentQuad): Float {
        val polyA = a.normalizedOrder().points()
        val polyB = b.normalizedOrder().points()
        val inter = clipPolygon(polyA, polyB)
        if (inter.size < 3) return 0f
        val interArea = polygonArea(inter)
        val areaA = polygonArea(polyA)
        val areaB = polygonArea(polyB)
        val union = areaA + areaB - interArea
        return if (union <= 1e-4f) 0f else (interArea / union).coerceIn(0f, 1f)
    }

    private fun clipPolygon(subject: List<PointF2>, clipper: List<PointF2>): List<PointF2> {
        var output = subject
        // Clipper points are clockwise in image space (+y down); interior is to the RIGHT of edge (e1 -> e2)
        // which corresponds to cross(e2 - e1, p - e1) >= 0.
        for (i in clipper.indices) {
            val e1 = clipper[i]
            val e2 = clipper[(i + 1) % clipper.size]
            val input = output
            if (input.isEmpty()) return emptyList()
            val next = ArrayList<PointF2>(input.size + 2)
            var s = input.last()
            for (e in input) {
                val eInside = isInsideEdge(e1, e2, e)
                val sInside = isInsideEdge(e1, e2, s)
                if (eInside) {
                    if (!sInside) {
                        intersectSegments(s, e, e1, e2)?.let { next.add(it) }
                    }
                    next.add(e)
                } else if (sInside) {
                    intersectSegments(s, e, e1, e2)?.let { next.add(it) }
                }
                s = e
            }
            output = next
        }
        return output
    }

    private fun isInsideEdge(e1: PointF2, e2: PointF2, p: PointF2): Boolean {
        return (e2.x - e1.x) * (p.y - e1.y) - (e2.y - e1.y) * (p.x - e1.x) >= -1e-3f
    }

    private fun intersectSegments(a: PointF2, b: PointF2, c: PointF2, d: PointF2): PointF2? {
        val a1 = b.y - a.y
        val b1 = a.x - b.x
        val c1 = a1 * a.x + b1 * a.y

        val a2 = d.y - c.y
        val b2 = c.x - d.x
        val c2 = a2 * c.x + b2 * c.y

        val det = a1 * b2 - a2 * b1
        if (abs(det) < 1e-6f) return null
        return PointF2((b2 * c1 - b1 * c2) / det, (a1 * c2 - a2 * c1) / det)
    }

    private fun polygonArea(pts: List<PointF2>): Float {
        if (pts.size < 3) return 0f
        var sum = 0f
        for (i in pts.indices) {
            val p1 = pts[i]
            val p2 = pts[(i + 1) % pts.size]
            sum += p1.x * p2.y - p2.x * p1.y
        }
        return abs(sum) * 0.5f
    }
}
