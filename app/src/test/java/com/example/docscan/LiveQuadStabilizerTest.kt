package com.example.docscan

import com.example.docscan.engine.LiveQuadStabilizer
import com.example.docscan.engine.TrackingState
import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.PointF2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveQuadStabilizerTest {

    private fun quadAt(x: Float, y: Float, w: Float = 200f, h: Float = 280f, conf: Float = 0.80f) =
        DocumentQuad(
            tl = PointF2(x, y),
            tr = PointF2(x + w, y),
            br = PointF2(x + w, y + h),
            bl = PointF2(x, y + h),
            confidence = conf
        )

    @Test
    fun `rejects single-frame outlier jump when stationary`() {
        val stabilizer = LiveQuadStabilizer()
        val base = quadAt(100f, 80f, conf = 0.85f)
        val lockOut = stabilizer.updateDetailed(base, motionScore = 0.05f)
        assertEquals(TrackingState.LOCKED, lockOut.state)

        // Sudden 1-frame false detection across the desk
        val outlier = quadAt(360f, 220f, conf = 0.72f)
        val afterOutlier = stabilizer.updateDetailed(outlier, motionScore = 0.05f)
        assertEquals(TrackingState.HOLDING, afterOutlier.state)
        assertEquals(outlier, afterOutlier.rawQuad)
        assertEquals(base.tl.x, afterOutlier.stabilizedQuad!!.tl.x, 0.01f)
    }

    @Test
    fun `switches region only after consistent confirmation`() {
        val stabilizer = LiveQuadStabilizer(requiredSwitchFrames = 3)
        val first = quadAt(80f, 60f, conf = 0.85f)
        stabilizer.updateDetailed(first, motionScore = 0.1f)

        val second = quadAt(320f, 180f, conf = 0.82f)
        assertEquals(TrackingState.HOLDING, stabilizer.updateDetailed(second, 0.1f).state)
        assertEquals(TrackingState.HOLDING, stabilizer.updateDetailed(second, 0.1f).state)
        val switched = stabilizer.updateDetailed(second, 0.1f)
        assertEquals(TrackingState.LOCKED, switched.state)
        assertEquals(second.tl.x, switched.stabilizedQuad!!.tl.x, 1f)
    }

    @Test
    fun `fast coherent motion adapts quickly with minimal lag`() {
        val stabilizer = LiveQuadStabilizer()
        val q0 = quadAt(100f, 100f, conf = 0.85f)
        stabilizer.updateDetailed(q0, motionScore = 0.0f)

        val moved = quadAt(130f, 100f, conf = 0.85f)
        val out = stabilizer.updateDetailed(moved, motionScore = 0.70f)
        assertEquals(TrackingState.LOCKED, out.state)
        // High alpha should move more than 65% of the way in one frame
        val stab = out.stabilizedQuad
        assertNotNull(stab)
        assertTrue("Expected fast catch-up, got x=${stab!!.tl.x}", stab.tl.x >= 120f)
    }

    @Test
    fun `stationary micro-jitter is heavily damped`() {
        val stabilizer = LiveQuadStabilizer()
        val q0 = quadAt(120f, 90f, conf = 0.82f)
        stabilizer.updateDetailed(q0, motionScore = 0.04f)

        val jittered = quadAt(122f, 91f, conf = 0.82f)
        val out = stabilizer.updateDetailed(jittered, motionScore = 0.04f)
        val stab = out.stabilizedQuad
        assertNotNull(stab)
        assertTrue("Deadband should keep x shift < 0.3px, got ${stab!!.tl.x - 120f}",
            stab.tl.x - 120f < 0.3f)
    }

    @Test
    fun `holds briefly on missing frames then returns to searching`() {
        val stabilizer = LiveQuadStabilizer(maxHoldFramesStatic = 3, maxHoldFramesMoving = 1)
        stabilizer.updateDetailed(quadAt(100f, 100f, conf = 0.85f), motionScore = 0.0f)

        repeat(3) {
            val hold = stabilizer.updateDetailed(null, motionScore = 0.05f)
            assertEquals(TrackingState.HOLDING, hold.state)
            assertNotNull(hold.stabilizedQuad)
        }
        val lost = stabilizer.updateDetailed(null, motionScore = 0.05f)
        assertEquals(TrackingState.SEARCHING, lost.state)
        assertNull(lost.stabilizedQuad)
    }

    @Test
    fun `stationary dwell ramps stabilityScore to full auto-capture readiness`() {
        val stabilizer = LiveQuadStabilizer()
        val steady = quadAt(120f, 90f, conf = 0.85f)
        var lastScore = 0f
        repeat(18) {
            val out = stabilizer.updateDetailed(steady, motionScore = 0.03f)
            assertEquals(TrackingState.LOCKED, out.state)
            lastScore = out.stabilityScore
        }
        assertEquals(1.0f, lastScore, 0.01f)

        val moved = quadAt(160f, 110f, conf = 0.85f)
        val movedOut = stabilizer.updateDetailed(moved, motionScore = 0.65f)
        assertTrue("Motion should drop stabilityScore, got ${movedOut.stabilityScore}", movedOut.stabilityScore < 0.9f)
    }

    @Test
    fun `antiShakeMode suppresses larger jitter and extends hold window`() {
        val stabilizer = LiveQuadStabilizer(maxHoldFramesStatic = 4, maxHoldFramesMoving = 2)
        val base = quadAt(100f, 100f, conf = 0.85f)
        stabilizer.updateDetailed(base, motionScore = 0.05f, antiShakeMode = true)

        // ~3px shake (~0.009 * diag) should stay within anti-shake deadband
        val shaken = quadAt(103f, 102f, conf = 0.85f)
        val out = stabilizer.updateDetailed(shaken, motionScore = 0.19f, antiShakeMode = true)
        val stabilized = requireNotNull(out.stabilizedQuad)
        assertTrue("Anti-shake deadband should keep shift < 0.15px, got ${stabilized.tl.x - 100f}",
            stabilized.tl.x - 100f < 0.15f)

        // Holds longer than default 4 frames during brief occlusion
        repeat(8) {
            val held = stabilizer.updateDetailed(null, motionScore = 0.10f, antiShakeMode = true)
            assertEquals(TrackingState.HOLDING, held.state)
        }
    }

    @Test
    fun `single-corner outlier jump is damped while calm corners hold`() {
        val stabilizer = LiveQuadStabilizer()
        val base = quadAt(100f, 100f, conf = 0.85f)
        stabilizer.updateDetailed(base, motionScore = 0.04f)

        // Simulate 3 calm corners and 1 corner (br) jumping 36px inward onto a table border
        val glitched = DocumentQuad(
            tl = PointF2(101f, 100f),
            tr = PointF2(301f, 100f),
            br = PointF2(264f, 344f),
            bl = PointF2(101f, 380f),
            confidence = 0.80f
        )
        val out = stabilizer.updateDetailed(glitched, motionScore = 0.06f)
        val stab = out.stabilizedQuad!!
        // Single outlier corner should not snap > 6px in 1 frame
        assertTrue("Expected outlier corner BR to stay damped near 300, got ${stab.br.x}", stab.br.x > 294f)
    }

    @Test
    fun `stabilityScore accumulates by wall-clock milliseconds independent of frame rate`() {
        val stab60fps = LiveQuadStabilizer(targetSteadyMs = 600f)
        val stab20fps = LiveQuadStabilizer(targetSteadyMs = 600f)
        val steady = quadAt(120f, 90f, conf = 0.85f)

        // Both run for ~320ms: 20 frames @ 16ms vs 6 frames @ 50ms -> neither should reach 1.0 yet
        var score60 = 0f
        repeat(20) {
            score60 = stab60fps.updateDetailed(steady, motionScore = 0.03f, frameIntervalMs = 16L).stabilityScore
        }
        var score20 = 0f
        repeat(7) {
            score20 = stab20fps.updateDetailed(steady, motionScore = 0.03f, frameIntervalMs = 50L).stabilityScore
        }
        assertTrue("60fps after 320ms should be ~0.5, got $score60", score60 in 0.40f..0.70f)
        assertTrue("20fps after 300ms should be ~0.5, got $score20", score20 in 0.40f..0.70f)

        // Continue another 350ms -> both hit 1.0
        repeat(24) { score60 = stab60fps.updateDetailed(steady, motionScore = 0.03f, frameIntervalMs = 16L).stabilityScore }
        repeat(8) { score20 = stab20fps.updateDetailed(steady, motionScore = 0.03f, frameIntervalMs = 50L).stabilityScore }
        assertEquals(1.0f, score60, 0.01f)
        assertEquals(1.0f, score20, 0.01f)
    }
}
