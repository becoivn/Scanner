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
}
