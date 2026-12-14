package com.example.docscan

import com.example.docscan.model.CoordinateMapper
import com.example.docscan.model.CropBounds
import com.example.docscan.model.FrameMappingSpec
import com.example.docscan.model.PointF2
import org.junit.Assert.assertEquals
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
            scaleMode = com.example.docscan.model.PreviewScaleMode.FIT_CENTER
        )
        // scale = min(1000/800=1.25, 1500/600=2.5) = 1.25 -> oy = (1500 - 600*1.25)/2 = 375
        val tl = CoordinateMapper.mapPoint(PointF2(0f, 0f), spec)
        assertEquals(0f, tl.x, 0.1f)
        assertEquals(375f, tl.y, 0.1f)
        val br = CoordinateMapper.mapPoint(PointF2(800f, 600f), spec)
        assertEquals(1000f, br.x, 0.1f)
        assertEquals(1125f, br.y, 0.1f)
    }
}
