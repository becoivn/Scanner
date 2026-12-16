package com.example.docscan

import com.example.docscan.engine.MotionEstimator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionEstimatorTest {

    @Test
    fun `ignores uniform auto-exposure brightness flicker`() {
        val estimator = MotionEstimator()
        val w = 320
        val h = 240
        val frame1 = makeDocFrame(w, h, docX = 80, docY = 50, base = 40, doc = 180)
        val frame2 = makeDocFrame(w, h, docX = 80, docY = 50, base = 75, doc = 215)

        assertEquals(0f, estimator.computeMotionDiff(frame1, w, h, w), 0.001f)
        val flickerMotion = estimator.computeMotionDiff(frame2, w, h, w)
        assertTrue("Exposure flicker should stay near zero, got $flickerMotion", flickerMotion < 0.08f)
    }

    @Test
    fun `detects strong spatial shift of document`() {
        val estimator = MotionEstimator()
        val w = 320
        val h = 240
        val frame1 = makeDocFrame(w, h, docX = 40, docY = 40, base = 45, doc = 215)
        val frame2 = makeDocFrame(w, h, docX = 120, docY = 85, base = 45, doc = 215)

        estimator.computeMotionDiff(frame1, w, h, w)
        val motion = estimator.computeMotionDiff(frame2, w, h, w)
        assertTrue("Expected high motion score for shifted doc, got $motion", motion >= 0.55f)
    }

    @Test
    fun `estimateMotion recovers coherent translation vector dx dy`() {
        val estimator = MotionEstimator()
        val w = 320
        val h = 240
        val frame1 = makeDocFrame(w, h, docX = 60, docY = 50, base = 45, doc = 215)
        // Shift right by ~16px and down by ~13px (~1 grid cell)
        val frame2 = makeDocFrame(w, h, docX = 76, docY = 63, base = 45, doc = 215)

        estimator.estimateMotion(frame1, w, h, w)
        val est = estimator.estimateMotion(frame2, w, h, w)
        assertTrue("Expected positive dx, got ${est.dx}", est.dx > 6f)
        assertTrue("Expected positive dy, got ${est.dy}", est.dy > 4f)
    }

    private fun makeDocFrame(w: Int, h: Int, docX: Int, docY: Int, base: Int, doc: Int): ByteArray {
        val out = ByteArray(w * h) { base.toByte() }
        for (y in docY until (docY + 120).coerceAtMost(h)) {
            for (x in docX until (docX + 140).coerceAtMost(w)) {
                out[y * w + x] = doc.toByte()
            }
        }
        return out
    }
}
