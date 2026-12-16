package com.example.docscan

import com.example.docscan.engine.DocumentDetector
import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.PointF2
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class DocumentDetectorTest {

    private val detector = DocumentDetector()

    @Test
    fun `detects axis-aligned A4 paper with tight corner accuracy`() {
        val w = 640
        val h = 480
        val expected = DocumentQuad(
            tl = PointF2(150f, 70f),
            tr = PointF2(470f, 70f),
            br = PointF2(470f, 410f),
            bl = PointF2(150f, 410f)
        )
        val y = renderQuadScene(w, h, rowStride = 704, quad = expected, bgLuma = 45, docLuma = 225, withText = true)
        val result = detector.detect(y, w, h, rowStride = 704, pixelStride = 1)
        assertNotNull("Expected quad for axis-aligned paper", result)
        val detected = result!!.quad.normalizedOrder()
        val meanErr = meanCornerError(expected, detected)
        assertTrue("Mean corner error too high: $meanErr px", meanErr <= 5.0f)
        assertTrue("Confidence too low: ${detected.confidence}", detected.confidence >= 0.50f)
    }

    @Test
    fun `detects 45 degree rotated document without diamond extrema failure`() {
        val w = 640
        val h = 480
        val expected = rotatedRectQuad(cx = 320f, cy = 240f, rw = 240f, rh = 310f, angleDeg = 45f)
        val y = renderQuadScene(w, h, rowStride = 640, quad = expected, bgLuma = 55, docLuma = 220, withText = true)
        val result = detector.detect(y, w, h, rowStride = 640, pixelStride = 1)
        assertNotNull("Expected quad for 45-degree rotated paper", result)
        val detected = result!!.quad.normalizedOrder()
        val meanErr = meanCornerError(expected, detected)
        assertTrue("45-deg rotated corner error too high: $meanErr px", meanErr <= 6.5f)
    }

    @Test
    fun `detects perspective trapezoid on low contrast desk`() {
        val w = 640
        val h = 480
        val expected = DocumentQuad(
            tl = PointF2(180f, 80f),
            tr = PointF2(455f, 92f),
            br = PointF2(505f, 405f),
            bl = PointF2(130f, 392f)
        )
        val y = renderQuadScene(w, h, rowStride = 640, quad = expected, bgLuma = 135, docLuma = 205, withText = true)
        val result = detector.detect(y, w, h, rowStride = 640, pixelStride = 1)
        assertNotNull("Expected quad for perspective trapezoid", result)
        val detected = result!!.quad.normalizedOrder()
        val meanErr = meanCornerError(expected, detected)
        assertTrue("Trapezoid corner error too high: $meanErr px", meanErr <= 6.0f)
    }

    @Test
    fun `recovers document when one side is partially occluded`() {
        val w = 640
        val h = 480
        val expected = rotatedRectQuad(cx = 320f, cy = 240f, rw = 250f, rh = 320f, angleDeg = 18f)
        val y = renderQuadScene(w, h, rowStride = 640, quad = expected, bgLuma = 50, docLuma = 225, withText = false)
        // Paint a dark occluding bar (like a thumb/pen) across ~32% of the right edge
        for (py in 180 until 290) {
            for (px in 370 until 495) {
                y[py * 640 + px] = 60.toByte()
            }
        }
        val result = detector.detect(y, w, h, rowStride = 640, pixelStride = 1)
        assertNotNull("Expected quad recovery with 1 partially occluded edge", result)
        val detected = result!!.quad.normalizedOrder()
        val meanErr = meanCornerError(expected, detected)
        assertTrue("Occluded quad error too high: $meanErr px", meanErr <= 8.0f)
    }

    @Test
    fun `rejects striped grid background without a document`() {
        val w = 640
        val h = 480
        val y = ByteArray(w * h)
        for (py in 0 until h) {
            for (px in 0 until w) {
                val stripe = ((px / 32) + (py / 32)) % 2 == 0
                y[py * w + px] = (if (stripe) 160 else 95).toByte()
            }
        }
        val result = detector.detect(y, w, h, rowStride = w, pixelStride = 1)
        assertNull("Grid pattern must not trigger false positive document detection", result)
    }

    @Test
    fun `rejects uniform empty frame`() {
        val w = 640
        val h = 480
        val y = ByteArray(w * h) { 120.toByte() }
        val result = detector.detect(y, w, h, rowStride = w, pixelStride = 1)
        assertNull(result)
    }

    @Test
    fun `normalizedOrder produces clockwise positive signed area`() {
        val scrambled = DocumentQuad(
            tl = PointF2(300f, 300f),
            tr = PointF2(100f, 100f),
            br = PointF2(100f, 300f),
            bl = PointF2(300f, 100f)
        )
        val norm = scrambled.normalizedOrder()
        assertTrue("Signed area must be positive clockwise", norm.signedArea() > 0f)
        assertTrue("Top-left should be (100, 100)", norm.tl == PointF2(100f, 100f))
        assertTrue("Bottom-right should be (300, 300)", norm.br == PointF2(300f, 300f))
    }

    @Test
    fun `temporal previousQuad prior maintains lock across slightly shifted frame`() {
        val w = 640
        val h = 480
        val frame1Quad = rotatedRectQuad(cx = 315f, cy = 240f, rw = 240f, rh = 310f, angleDeg = 8f)
        val y1 = renderQuadScene(w, h, rowStride = w, quad = frame1Quad, bgLuma = 90, docLuma = 215, withText = true)
        val res1 = detector.detect(y1, w, h, rowStride = w, pixelStride = 1)
        assertNotNull(res1)

        val frame2Quad = rotatedRectQuad(cx = 321f, cy = 243f, rw = 240f, rh = 310f, angleDeg = 8f)
        val y2 = renderQuadScene(w, h, rowStride = w, quad = frame2Quad, bgLuma = 90, docLuma = 215, withText = true)
        val res2 = detector.detect(y2, w, h, rowStride = w, pixelStride = 1, previousQuad = res1!!.quad)
        assertNotNull("Expected tracked quad with previousQuad prior", res2)
        val err = meanCornerError(frame2Quad, res2!!.quad)
        assertTrue("Tracked corner error too high: $err px", err <= 6.0f)
    }

    private fun rotatedRectQuad(cx: Float, cy: Float, rw: Float, rh: Float, angleDeg: Float): DocumentQuad {
        val rad = Math.toRadians(angleDeg.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        val hw = rw * 0.5f
        val hh = rh * 0.5f
        fun rot(lx: Float, ly: Float) = PointF2(cx + lx * c - ly * s, cy + lx * s + ly * c)
        return DocumentQuad(
            rot(-hw, -hh),
            rot(hw, -hh),
            rot(hw, hh),
            rot(-hw, hh)
        ).normalizedOrder()
    }

    private fun renderQuadScene(
        w: Int,
        h: Int,
        rowStride: Int,
        quad: DocumentQuad,
        bgLuma: Int,
        docLuma: Int,
        withText: Boolean
    ): ByteArray {
        val buf = ByteArray(rowStride * h) { bgLuma.toByte() }
        val pts = quad.points()
        for (y in 0 until h) {
            val row = y * rowStride
            for (x in 0 until w) {
                val inside = pointInConvexQuad(x + 0.5f, y + 0.5f, pts)
                if (inside) {
                    var luma = docLuma
                    if (withText && y % 22 in 8..11 && x % 90 in 18..74) {
                        // Interior printed text lines inset from border
                        val distEdge = minEdgeDistance(x.toFloat(), y.toFloat(), pts)
                        if (distEdge > 26f) luma = (docLuma - 105).coerceAtLeast(30)
                    }
                    buf[row + x] = luma.toByte()
                } else {
                    // Subtle desk texture
                    val grain = ((x * 7 + y * 13) % 7) - 3
                    buf[row + x] = (bgLuma + grain).coerceIn(0, 255).toByte()
                }
            }
        }
        return buf
    }

    private fun pointInConvexQuad(px: Float, py: Float, pts: List<PointF2>): Boolean {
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

    private fun minEdgeDistance(px: Float, py: Float, pts: List<PointF2>): Float {
        var best = Float.POSITIVE_INFINITY
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) and 3]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len = hypot(dx, dy).coerceAtLeast(1f)
            val d = kotlin.math.abs(dx * (py - a.y) - dy * (px - a.x)) / len
            best = min(best, d)
        }
        return best
    }

    private fun meanCornerError(expected: DocumentQuad, actual: DocumentQuad): Float {
        val e = expected.normalizedOrder().points()
        val a = actual.normalizedOrder().points()
        var sum = 0f
        for (i in 0 until 4) {
            sum += hypot(e[i].x - a[i].x, e[i].y - a[i].y)
        }
        return sum * 0.25f
    }
}
