package com.example.docscan

import com.example.docscan.engine.DocumentDetector
import com.example.docscan.engine.LiveQuadStabilizer
import com.example.docscan.engine.MotionEstimator
import com.example.docscan.engine.TrackingState
import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.PointF2
import com.example.docscan.model.QuadMetrics
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * V0.4 Multi-Scenario Benchmark & Temporal Evaluation Harness.
 * Simulates diverse paper orientations, low-contrast desks, wood grain, diagonal shadows,
 * mild paper curl, sensor noise, negative backgrounds, and multi-frame camera motion sequences.
 */
class DocumentEvaluationBenchmarkTest {

    private data class PositiveCase(
        val name: String,
        val expected: DocumentQuad,
        val yPlane: ByteArray
    )

    private data class NegativeCase(
        val name: String,
        val yPlane: ByteArray
    )

    @Test
    fun `evaluate multi-scenario dataset accuracy, false-positive rate, and latency`() {
        val w = 640
        val h = 480
        val detector = DocumentDetector()

        val positives = listOf(
            PositiveCase(
                name = "S1_dark_desk_15deg",
                expected = rotatedRectQuad(320f, 240f, 240f, 320f, 15f),
                yPlane = renderScenario(w, h, rotatedRectQuad(320f, 240f, 240f, 320f, 15f), bgType = BgType.MATTE_DARK, docLuma = 220, bgLuma = 48, withText = true)
            ),
            PositiveCase(
                name = "S2_light_desk_low_contrast",
                expected = rotatedRectQuad(310f, 245f, 235f, 315f, -12f),
                yPlane = renderScenario(w, h, rotatedRectQuad(310f, 245f, 235f, 315f, -12f), bgType = BgType.MATTE_LIGHT, docLuma = 212, bgLuma = 174, withText = true)
            ),
            PositiveCase(
                name = "S3_wood_grain_desk_28deg",
                expected = rotatedRectQuad(325f, 240f, 230f, 305f, 28f),
                yPlane = renderScenario(w, h, rotatedRectQuad(325f, 240f, 230f, 305f, 28f), bgType = BgType.WOOD_GRAIN, docLuma = 222, bgLuma = 105, withText = true)
            ),
            PositiveCase(
                name = "S4_diagonal_shadow_across_paper",
                expected = rotatedRectQuad(320f, 240f, 240f, 310f, 8f),
                yPlane = renderScenario(w, h, rotatedRectQuad(320f, 240f, 240f, 310f, 8f), bgType = BgType.MATTE_DARK, docLuma = 224, bgLuma = 60, withText = true, diagonalShadow = true)
            ),
            PositiveCase(
                name = "S5_perspective_trapezoid_noisy",
                expected = DocumentQuad(PointF2(175f, 75f), PointF2(455f, 95f), PointF2(505f, 405f), PointF2(130f, 390f)),
                yPlane = renderScenario(w, h, DocumentQuad(PointF2(175f, 75f), PointF2(455f, 95f), PointF2(505f, 405f), PointF2(130f, 390f)), bgType = BgType.TILED_DESK, docLuma = 215, bgLuma = 90, withText = true, sensorNoise = 10)
            ),
            PositiveCase(
                name = "S6_45deg_rotated_sheet",
                expected = rotatedRectQuad(320f, 240f, 220f, 290f, 45f),
                yPlane = renderScenario(w, h, rotatedRectQuad(320f, 240f, 220f, 290f, 45f), bgType = BgType.WOOD_GRAIN, docLuma = 225, bgLuma = 85, withText = true)
            ),
            PositiveCase(
                name = "S7_partially_occluded_edge",
                expected = rotatedRectQuad(320f, 240f, 240f, 310f, -18f),
                yPlane = renderScenario(w, h, rotatedRectQuad(320f, 240f, 240f, 310f, -18f), bgType = BgType.MATTE_DARK, docLuma = 220, bgLuma = 55, withText = true, occludeRightEdge = true)
            ),
            PositiveCase(
                name = "S8_dark_folder_on_white_desk",
                expected = rotatedRectQuad(320f, 240f, 240f, 310f, 10f),
                yPlane = renderScenario(w, h, rotatedRectQuad(320f, 240f, 240f, 310f, 10f), bgType = BgType.MATTE_LIGHT, docLuma = 65, bgLuma = 220, withText = false)
            )
        )

        val negatives = listOf(
            NegativeCase("N1_wood_grain_empty", renderNegative(w, h, BgType.WOOD_GRAIN, 110)),
            NegativeCase("N2_tiled_floor_grid", renderNegative(w, h, BgType.TILED_DESK, 100)),
            NegativeCase("N3_half_shadow_desk", renderNegative(w, h, BgType.MATTE_DARK, 80, diagonalShadow = true)),
            NegativeCase("N4_noisy_keyboard_stripes", renderNegative(w, h, BgType.KEYBOARD_CLUTTER, 95))
        )

        // Warm up JIT
        repeat(3) { detector.detect(positives[0].yPlane, w, h, w) }

        val latenciesMs = ArrayList<Double>()
        var tp = 0
        var totalIou = 0f
        val failures = ArrayList<String>()

        for (case in positives) {
            val t0 = System.nanoTime()
            val result = detector.detect(case.yPlane, w, h, w)
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            latenciesMs.add(ms)

            if (result == null) {
                failures.add("${case.name}: MISSED (null)")
                continue
            }
            val iou = QuadMetrics.iou(case.expected, result.quad)
            val err = QuadMetrics.meanCornerError(case.expected, result.quad)
            totalIou += iou
            if (iou >= 0.85f) {
                tp++
            } else {
                failures.add("${case.name}: LOW_IOU=${"%.3f".format(iou)}, err=${"%.1f".format(err)}px")
            }
            println("[V0.4 POS] ${case.name}: IoU=${"%.3f".format(iou)} err=${"%.2f".format(err)}px conf=${"%.2f".format(result.quality)} time=${"%.2f".format(ms)}ms")
        }

        var fp = 0
        for (neg in negatives) {
            val t0 = System.nanoTime()
            val result = detector.detect(neg.yPlane, w, h, w)
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            latenciesMs.add(ms)
            if (result != null) {
                fp++
                failures.add("${neg.name}: FALSE_POSITIVE conf=${"%.2f".format(result.quality)}")
            }
            println("[V0.4 NEG] ${neg.name}: detected=${result != null} time=${"%.2f".format(ms)}ms")
        }

        latenciesMs.sort()
        val meanMs = latenciesMs.average()
        val p95Ms = latenciesMs[((latenciesMs.size - 1) * 0.95).toInt()]
        val tpr = tp.toFloat() / positives.size
        val fpr = fp.toFloat() / negatives.size
        val meanIou = if (positives.isNotEmpty()) totalIou / positives.size else 0f

        println(
            "[V0.4 SUMMARY] TPR=${"%.1f".format(tpr * 100)}% ($tp/${positives.size}) " +
                "FPR=${"%.1f".format(fpr * 100)}% ($fp/${negatives.size}) " +
                "MeanIoU=${"%.3f".format(meanIou)} MeanLatency=${"%.2f".format(meanMs)}ms " +
                "P95=${"%.2f".format(p95Ms)}ms EstMaxFPS=${"%.1f".format(1000.0 / meanMs)}"
        )

        assertTrue("Failures: $failures", failures.isEmpty())
        assertTrue("Expected MeanIoU >= 0.90, got $meanIou", meanIou >= 0.90f)
        assertTrue("Expected FPR == 0%, got $fpr", fp == 0)
    }

    @Test
    fun `evaluate temporal sequence acquisition latency, panning lag, and drop resilience`() {
        val w = 640
        val h = 480
        val detector = DocumentDetector()
        val motionEstimator = MotionEstimator()
        val stabilizer = LiveQuadStabilizer()

        var framesToLock = -1
        var dropsDuringActive = 0
        var maxPanLagPx = 0f

        // Frames 0..2: empty wood-grain desk
        // Frames 3..14: paper enters and pans smoothly rightwards by 8px/frame
        // Frames 15..16: 2 blurred/missing frames while held
        // Frames 17..21: paper settles with slight sensor noise
        for (f in 0 until 22) {
            val expected: DocumentQuad? = when {
                f < 3 -> null
                f in 15..16 -> rotatedRectQuad(320f + (14 - 3) * 8f, 240f, 230f, 300f, 12f)
                else -> {
                    val shift = (min(f, 14) - 3) * 8f
                    rotatedRectQuad(270f + shift, 240f, 230f, 300f, 12f)
                }
            }
            val yPlane = when {
                f < 3 -> renderNegative(w, h, BgType.WOOD_GRAIN, 95)
                f in 15..16 -> renderNegative(w, h, BgType.WOOD_GRAIN, 95) // Simulate transient miss
                else -> renderScenario(w, h, expected!!, BgType.WOOD_GRAIN, docLuma = 220, bgLuma = 85, withText = true, sensorNoise = 6)
            }

            val motionEst = motionEstimator.estimateMotion(yPlane, w, h, w)
            val detected = detector.detect(yPlane, w, h, w)
            val stabOut = stabilizer.updateDetailed(
                current = detected?.quad,
                motionScore = motionEst.score,
                shiftX = motionEst.dx,
                shiftY = motionEst.dy
            )

            if (f >= 3 && framesToLock < 0 && stabOut.state == TrackingState.LOCKED) {
                framesToLock = f - 3 + 1
            }
            if (f in 5..21 && stabOut.stabilizedQuad == null) {
                dropsDuringActive++
            }
            val stabQuad = stabOut.stabilizedQuad
            if (f in 6..14 && stabQuad != null && expected != null) {
                val lag = QuadMetrics.meanCornerError(expected, stabQuad)
                if (lag > maxPanLagPx) maxPanLagPx = lag
            }
        }

        println("[V0.4 TEMPORAL] framesToLock=$framesToLock dropsDuringActive=$dropsDuringActive maxPanLag=${"%.2f".format(maxPanLagPx)}px")
        assertTrue("Expected lock within 3 frames, got $framesToLock", framesToLock in 1..3)
        assertTrue("Expected 0 visible drops during transient misses, got $dropsDuringActive", dropsDuringActive == 0)
        assertTrue("Expected panning lag <= 18px, got $maxPanLagPx", maxPanLagPx <= 18f)
    }

    private enum class BgType { MATTE_DARK, MATTE_LIGHT, WOOD_GRAIN, TILED_DESK, KEYBOARD_CLUTTER }

    private fun rotatedRectQuad(cx: Float, cy: Float, rw: Float, rh: Float, angleDeg: Float): DocumentQuad {
        val rad = Math.toRadians(angleDeg.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        val hw = rw * 0.5f
        val hh = rh * 0.5f
        fun rot(lx: Float, ly: Float) = PointF2(cx + lx * c - ly * s, cy + lx * s + ly * c)
        return DocumentQuad(rot(-hw, -hh), rot(hw, -hh), rot(hw, hh), rot(-hw, hh)).normalizedOrder()
    }

    private fun renderScenario(
        w: Int,
        h: Int,
        quad: DocumentQuad,
        bgType: BgType,
        docLuma: Int,
        bgLuma: Int,
        withText: Boolean,
        diagonalShadow: Boolean = false,
        sensorNoise: Int = 3,
        occludeRightEdge: Boolean = false
    ): ByteArray {
        val rng = Random(42)
        val buf = renderNegative(w, h, bgType, bgLuma, diagonalShadow = false, noise = sensorNoise)
        val pts = quad.points()

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val inside = pointInConvexQuad(x + 0.5f, y + 0.5f, pts)
                var v = buf[row + x].toInt() and 0xFF
                if (inside) {
                    v = docLuma + rng.nextInt(-sensorNoise, sensorNoise + 1)
                    if (withText && y % 22 in 8..11 && x % 85 in 14..70) {
                        if (minEdgeDistance(x.toFloat(), y.toFloat(), pts) > 24f) {
                            v = (docLuma - 95).coerceAtLeast(30)
                        }
                    }
                }
                if (diagonalShadow && (x * 0.65f + y * 0.85f) > 470f) {
                    v = (v * 0.62f).toInt()
                }
                buf[row + x] = v.coerceIn(0, 255).toByte()
            }
        }

        if (occludeRightEdge) {
            for (py in 185 until 285) {
                for (px in 380 until 510) {
                    buf[py * w + px] = 58.toByte()
                }
            }
        }
        return buf
    }

    private fun renderNegative(
        w: Int,
        h: Int,
        bgType: BgType,
        baseLuma: Int,
        diagonalShadow: Boolean = false,
        noise: Int = 3
    ): ByteArray {
        val rng = Random(7)
        val buf = ByteArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var v = when (bgType) {
                    BgType.MATTE_DARK, BgType.MATTE_LIGHT -> baseLuma
                    BgType.WOOD_GRAIN -> {
                        val grain = (sin(y * 0.22 + sin(x * 0.03) * 2.5) * 14.0).toInt()
                        baseLuma + grain
                    }
                    BgType.TILED_DESK -> {
                        val grout = (x % 96 < 3) || (y % 96 < 3)
                        if (grout) baseLuma - 38 else baseLuma
                    }
                    BgType.KEYBOARD_CLUTTER -> {
                        val key = (x in 80..560 && y in 120..360) && ((x % 34 in 3..29) && (y % 34 in 3..29))
                        if (key) baseLuma - 45 else baseLuma + 20
                    }
                }
                if (diagonalShadow && (x * 0.65f + y * 0.85f) > 430f) {
                    v = (v * 0.58f).toInt()
                }
                v += rng.nextInt(-noise, noise + 1)
                buf[row + x] = v.coerceIn(0, 255).toByte()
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
}
