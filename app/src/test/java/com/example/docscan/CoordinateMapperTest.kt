package com.example.docscan

import com.example.docscan.model.CoordinateMapper
import com.example.docscan.model.CropBounds
import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.FrameMappingSpec
import com.example.docscan.model.PointF2
import com.example.docscan.model.PreviewScaleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class CoordinateMapperTest {

    @Test
    fun `maps ViewPort cropped 90deg rotated buffer 1-to-1 onto portrait 9x20 preview`() {
        // 640x480 landscape buffer with ViewPort crop (0, 96, 640, 384) -> 640x288
        // Rotated 90deg -> 288x640 (exact 9:20 aspect matching 1080x2400 PreviewView)
        val spec = FrameMappingSpec(
            frameWidth = 640,
            frameHeight = 480,
            crop = CropBounds(0, 96, 640, 384),
            rotationDegrees = 90,
            viewWidth = 1080,
            viewHeight = 2400,
            isMirrored = false
        )

        val center = CoordinateMapper.mapPoint(PointF2(320f, 240f), spec)
        assertEquals(540f, center.x, 0.5f)
        assertEquals(1200f, center.y, 0.5f)

        // Bottom-left of cropRect (0, 384) rotates 90 deg CW to top-left (0, 0) on portrait screen
        val topLeftOnScreen = CoordinateMapper.mapPoint(PointF2(0f, 384f), spec)
        assertEquals(0f, topLeftOnScreen.x, 0.5f)
        assertEquals(0f, topLeftOnScreen.y, 0.5f)

        // Top-right of cropRect (640, 96) rotates 90 deg CW to bottom-right (1080, 2400)
        val bottomRightOnScreen = CoordinateMapper.mapPoint(PointF2(640f, 96f), spec)
        assertEquals(1080f, bottomRightOnScreen.x, 0.5f)
        assertEquals(2400f, bottomRightOnScreen.y, 0.5f)
    }

    @Test
    fun `applies FILL_CENTER crop offset when cropRect is uncropped 4x3 on 16x9 screen`() {
        val spec = FrameMappingSpec(
            frameWidth = 640,
            frameHeight = 480,
            crop = CropBounds(0, 0, 640, 480),
            rotationDegrees = 90, // rotated 480x640
            viewWidth = 1080,
            viewHeight = 1920,
            isMirrored = false
        )
        // scale = max(1080/480=2.25, 1920/640=3.0) = 3.0 -> ox = (1080 - 480*3)/2 = -180, oy = 0
        val center = CoordinateMapper.mapPoint(PointF2(320f, 240f), spec)
        assertEquals(540f, center.x, 0.5f)
        assertEquals(960f, center.y, 0.5f)

        val leftCropEdge = CoordinateMapper.mapPoint(PointF2(0f, 480f), spec)
        assertEquals(-180f, leftCropEdge.x, 0.5f)
        assertEquals(0f, leftCropEdge.y, 0.5f)
    }

    @Test
    fun `mirrors X coordinate for front-facing camera`() {
        val spec = FrameMappingSpec(
            frameWidth = 640,
            frameHeight = 480,
            crop = CropBounds(0, 0, 640, 480),
            rotationDegrees = 0,
            viewWidth = 640,
            viewHeight = 480,
            isMirrored = true
        )
        val mapped = CoordinateMapper.mapPoint(PointF2(100f, 120f), spec)
        assertEquals(540f, mapped.x, 0.1f)
        assertEquals(120f, mapped.y, 0.1f)
    }

    @Test
    fun `applies FIT_CENTER letterbox offset for test photo evaluation`() {
        val spec = FrameMappingSpec(
            frameWidth = 800,
            frameHeight = 600,
            crop = CropBounds(0, 0, 800, 600),
            rotationDegrees = 0,
            viewWidth = 1000,
            viewHeight = 1500,
            isMirrored = false,
            scaleMode = PreviewScaleMode.FIT_CENTER
        )
        // scale = min(1000/800=1.25, 1500/600=2.5) = 1.25 -> oy = (1500 - 600*1.25)/2 = 375
        val tl = CoordinateMapper.mapPoint(PointF2(0f, 0f), spec)
        assertEquals(0f, tl.x, 0.1f)
        assertEquals(375f, tl.y, 0.1f)
        val br = CoordinateMapper.mapPoint(PointF2(800f, 600f), spec)
        assertEquals(1000f, br.x, 0.1f)
        assertEquals(1125f, br.y, 0.1f)
    }

    @Test
    fun `mapAnalysisQuadToBitmap uses full 4x3 frame on uncropped 3x4 capture JPEG despite 9x20 viewport crop`() {
        // 640x480 analysis buffer rotated 90deg -> 480x640 upright (3:4), with viewport crop 9:20
        val quad = DocumentQuad(
            tl = PointF2(80f, 360f),
            tr = PointF2(560f, 360f),
            br = PointF2(560f, 120f),
            bl = PointF2(80f, 120f),
            confidence = 0.88f
        )
        val mapped = CoordinateMapper.mapAnalysisQuadToBitmap(
            quad = quad,
            frameWidth = 640,
            frameHeight = 480,
            cropBounds = CropBounds(0, 96, 640, 384),
            rotationDegrees = 90,
            bitmapWidth = 1080,
            bitmapHeight = 1440
        )
        // Scale from 480x640 -> 1080x1440 is 2.25 uniformly:
        // Raw point (80, 360) rotated 90deg in 640x480 = (480-360, 80) = (120, 80) -> (270, 180)
        // Raw point (560, 120) rotated 90deg in 640x480 = (480-120, 560) = (360, 560) -> (810, 1260)
        assertEquals(270f, mapped.tl.x, 0.5f)
        assertEquals(180f, mapped.tl.y, 0.5f)
        assertEquals(810f, mapped.br.x, 0.5f)
        assertEquals(1260f, mapped.br.y, 0.5f)
    }

    @Test
    fun `mapAnalysisQuadToBitmap uses cropBounds when capture JPEG matches 9x20 viewport aspect`() {
        val quad = DocumentQuad(
            tl = PointF2(64f, 336f),
            tr = PointF2(576f, 336f),
            br = PointF2(576f, 144f),
            bl = PointF2(64f, 144f),
            confidence = 0.88f
        )
        val mapped = CoordinateMapper.mapAnalysisQuadToBitmap(
            quad = quad,
            frameWidth = 640,
            frameHeight = 480,
            cropBounds = CropBounds(0, 96, 640, 384),
            rotationDegrees = 90,
            bitmapWidth = 576,
            bitmapHeight = 1280
        )
        // Crop is 640x288 rotated 90deg -> 288x640 scaled by 2.0 to 576x1280:
        // x in crop: (336-96)=240 -> rotX = 288-240 = 48 -> *2 = 96; (144-96)=48 -> rotX=240 -> *2 = 480
        assertEquals(96f, mapped.tl.x, 0.5f)
        assertEquals(128f, mapped.tl.y, 0.5f)
        assertEquals(480f, mapped.br.x, 0.5f)
        assertEquals(1152f, mapped.br.y, 0.5f)
    }

    @Test
    fun `chooseCaptureQuad rejects shrunk top-bottom still quad and preserves live quad`() {
        val live = DocumentQuad(
            tl = PointF2(240f, 160f),
            tr = PointF2(840f, 160f),
            br = PointF2(840f, 1280f),
            bl = PointF2(240f, 1280f),
            confidence = 0.85f
        )
        // Still quad shrinks top & bottom inward (simulating book top/bottom edge gap)
        val shrunkStill = DocumentQuad(
            tl = PointF2(242f, 240f),
            tr = PointF2(838f, 240f),
            br = PointF2(838f, 1200f),
            bl = PointF2(242f, 1200f),
            confidence = 0.90f
        )
        val chosen = CoordinateMapper.chooseCaptureQuad(
            mappedLiveQuad = live,
            stillQuad = shrunkStill,
            bitmapWidth = 1080,
            bitmapHeight = 1440,
            isPinned = false
        )
        assertNotNull(chosen)
        assertEquals(160f, chosen!!.tl.y, 0.1f)
        assertEquals(1280f, chosen.br.y, 0.1f)
    }

    @Test
    fun `chooseCaptureQuad accepts tight sub-pixel still refinement matching live extent`() {
        val live = DocumentQuad(
            tl = PointF2(240f, 160f),
            tr = PointF2(840f, 160f),
            br = PointF2(840f, 1280f),
            bl = PointF2(240f, 1280f),
            confidence = 0.85f
        )
        val refinedStill = DocumentQuad(
            tl = PointF2(238f, 158f),
            tr = PointF2(842f, 158f),
            br = PointF2(841f, 1282f),
            bl = PointF2(239f, 1281f),
            confidence = 0.89f
        )
        val chosen = CoordinateMapper.chooseCaptureQuad(
            mappedLiveQuad = live,
            stillQuad = refinedStill,
            bitmapWidth = 1080,
            bitmapHeight = 1440,
            isPinned = false
        )
        assertNotNull(chosen)
        assertEquals(158f, chosen!!.tl.y, 0.1f)
        assertEquals(1282f, chosen.br.y, 0.1f)
    }
}
