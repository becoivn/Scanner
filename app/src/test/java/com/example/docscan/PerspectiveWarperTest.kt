package com.example.docscan

import com.example.docscan.engine.PerspectiveWarper
import com.example.docscan.engine.ScanFilterMode
import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.PointF2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PerspectiveWarperTest {

    @Test
    fun `homography maps output rectangle corners accurately to skewed trapezoid`() {
        val quad = DocumentQuad(
            tl = PointF2(180f, 110f),
            tr = PointF2(640f, 140f),
            br = PointF2(710f, 890f),
            bl = PointF2(120f, 850f)
        )
        val (dstW, dstH) = PerspectiveWarper.estimateOutputSize(quad, maxSide = 1600)
        val h = PerspectiveWarper.solveRectToQuadHomography(dstW.toFloat(), dstH.toFloat(), quad)
        assertNotNull("Expected valid homography matrix", h)
        val matrix = h!!

        val mappedTl = PerspectiveWarper.applyHomography(matrix, 0f, 0f)
        val mappedTr = PerspectiveWarper.applyHomography(matrix, dstW.toFloat(), 0f)
        val mappedBr = PerspectiveWarper.applyHomography(matrix, dstW.toFloat(), dstH.toFloat())
        val mappedBl = PerspectiveWarper.applyHomography(matrix, 0f, dstH.toFloat())

        assertEquals(quad.tl.x, mappedTl.x, 0.05f)
        assertEquals(quad.tl.y, mappedTl.y, 0.05f)
        assertEquals(quad.tr.x, mappedTr.x, 0.05f)
        assertEquals(quad.tr.y, mappedTr.y, 0.05f)
        assertEquals(quad.br.x, mappedBr.x, 0.05f)
        assertEquals(quad.br.y, mappedBr.y, 0.05f)
        assertEquals(quad.bl.x, mappedBl.x, 0.05f)
        assertEquals(quad.bl.y, mappedBl.y, 0.05f)
    }

    @Test
    fun `homography handles scrambled vertex order via normalizedOrder`() {
        val scrambled = DocumentQuad(
            tl = PointF2(500f, 700f),
            tr = PointF2(100f, 100f),
            br = PointF2(110f, 690f),
            bl = PointF2(480f, 120f)
        )
        val norm = scrambled.normalizedOrder()
        val h = PerspectiveWarper.solveRectToQuadHomography(400f, 600f, scrambled)
        assertNotNull(h)

        val mappedTl = PerspectiveWarper.applyHomography(h!!, 0f, 0f)
        val mappedBr = PerspectiveWarper.applyHomography(h, 400f, 600f)
        assertTrue(abs(mappedTl.x - norm.tl.x) < 0.05f && abs(mappedTl.y - norm.tl.y) < 0.05f)
        assertTrue(abs(mappedBr.x - norm.br.x) < 0.05f && abs(mappedBr.y - norm.br.y) < 0.05f)
    }

    @Test
    fun `estimateOutputSize preserves perspective aspect ratio and respects maxSide`() {
        val portraitA4 = DocumentQuad(
            tl = PointF2(100f, 100f),
            tr = PointF2(1100f, 100f),
            br = PointF2(1160f, 1560f),
            bl = PointF2(40f, 1560f)
        )
        val (w, h) = PerspectiveWarper.estimateOutputSize(portraitA4, maxSide = 1200)
        assertEquals(1200, h)
        assertTrue("Expected portrait width < height, got $w x $h", w in 800..950)
    }

    @Test
    fun `estimateOutputSize forceA4 enforces ISO A4 portrait and landscape proportions`() {
        val portraitSkewed = DocumentQuad(
            tl = PointF2(120f, 80f),
            tr = PointF2(880f, 110f),
            br = PointF2(930f, 1340f),
            bl = PointF2(80f, 1310f)
        )
        val (pw, ph) = PerspectiveWarper.estimateOutputSize(portraitSkewed, maxSide = 1600, forceA4 = true)
        assertEquals(1600, ph)
        assertEquals(1131, pw)

        val landscapeSkewed = DocumentQuad(
            tl = PointF2(80f, 120f),
            tr = PointF2(1380f, 100f),
            br = PointF2(1420f, 920f),
            bl = PointF2(60f, 900f)
        )
        val (lw, lh) = PerspectiveWarper.estimateOutputSize(landscapeSkewed, maxSide = 1600, forceA4 = true)
        assertEquals(1600, lw)
        assertEquals(1131, lh)
    }

    @Test
    fun `camscanner filters flatten shadow gradient, keep crisp dark ink, and preserve red stamp`() {
        val w = 160
        val h = 120
        val src = IntArray(w * h)
        for (y in 0 until h) {
            // Left side lit (225), right side cast under desk shadow (135)
            for (x in 0 until w) {
                val bg = if (x < w / 2) 224 else 136
                val isText = (y in 44..48 && x in 20..140 && (x % 6) < 4)
                val isStamp = (y in 76..88 && x in 96..112)
                src[y * w + x] = when {
                    isText -> (0xFF shl 24) or (34 shl 16) or (34 shl 8) or 34
                    isStamp -> (0xFF shl 24) or (175 shl 16) or (38 shl 8) or 42
                    else -> (0xFF shl 24) or (bg shl 16) or (bg shl 8) or bg
                }
            }
        }

        val shadowBgSampleIdx = 20 * w + 128
        val textSampleIdx = 46 * w + 32
        val stampSampleIdx = 82 * w + 104

        for (mode in ScanFilterMode.entries) {
            val out = PerspectiveWarper.applyFilterPixels(src, w, h, mode)
            assertEquals(src.size, out.size)

            val bgPixel = out[shadowBgSampleIdx]
            val bgLuma = (((bgPixel ushr 16) and 0xFF) + ((bgPixel ushr 8) and 0xFF) + (bgPixel and 0xFF)) / 3
            val inkPixel = out[textSampleIdx]
            val inkLuma = (((inkPixel ushr 16) and 0xFF) + ((inkPixel ushr 8) and 0xFF) + (inkPixel and 0xFF)) / 3

            if (mode != ScanFilterMode.ORIGINAL) {
                assertTrue("$mode should lift shadowed paper >= 175, got $bgLuma", bgLuma >= 175)
                assertTrue("$mode should keep text ink dark <= 90, got $inkLuma", inkLuma <= 90)
            }

            if (mode == ScanFilterMode.ENHANCED || mode == ScanFilterMode.AUTO_CLEAN) {
                val st = out[stampSampleIdx]
                val sr = (st ushr 16) and 0xFF
                val sg = (st ushr 8) and 0xFF
                assertTrue("$mode should preserve red stamp chroma (R=$sr, G=$sg)", sr - sg >= 80)
            }

            if (mode == ScanFilterMode.GRAYSCALE || mode == ScanFilterMode.BLACK_WHITE) {
                val p = out[stampSampleIdx]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                assertEquals(r, g)
                assertEquals(g, b)
            }
        }
    }
}
