package com.example.docscan

import com.example.docscan.engine.IdCardA4Config
import com.example.docscan.engine.IdCardComposer
import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.PointF2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IdCardComposerTest {

    @Test
    fun `mmToPx matches standard 300 dpi conversion`() {
        assertEquals(2480.315f, IdCardComposer.mmToPx(210.0f, 300), 0.1f)
        assertEquals(3507.874f, IdCardComposer.mmToPx(297.0f, 300), 0.1f)
        assertEquals(1011.023f, IdCardComposer.mmToPx(85.6f, 300), 0.1f)
        assertEquals(637.795f, IdCardComposer.mmToPx(54.0f, 300), 0.1f)
    }

    @Test
    fun `computeSheetLayout places two standard ISO ID-1 cards centered on 300 dpi A4`() {
        val layout = IdCardComposer.computeSheetLayout(IdCardA4Config(), dpi = 300)

        assertEquals(2480, layout.widthPx)
        assertEquals(3508, layout.heightPx)
        assertEquals(85.6f, layout.cardWidthMm, 0.01f)
        assertEquals(54.0f, layout.cardHeightMm, 0.01f)

        assertEquals(1011.0f, layout.frontSlot.width, 1.0f)
        assertEquals(638.0f, layout.frontSlot.height, 1.0f)
        assertEquals(layout.frontSlot.width, layout.backSlot.width, 0.01f)
        assertEquals(layout.frontSlot.height, layout.backSlot.height, 0.01f)

        // Horizontally centered
        val leftMargin = layout.frontSlot.left
        val rightMargin = layout.widthPx - layout.frontSlot.right
        assertEquals(leftMargin, rightMargin, 0.5f)
        assertEquals(layout.frontSlot.left, layout.backSlot.left, 0.01f)

        // Top margin 22 mm (~260 px) and gap 10 mm (~118 px)
        assertEquals(IdCardComposer.mmToPx(22f, 300), layout.frontSlot.top, 1.0f)
        val gapPx = layout.backSlot.top - layout.frontSlot.bottom
        assertEquals(IdCardComposer.mmToPx(10f, 300), gapPx, 1.0f)
    }

    @Test
    fun `computeSheetLayout scales both cards proportionally within A4 bounds`() {
        val base = IdCardComposer.computeSheetLayout(IdCardA4Config(scalePercent = 100f), dpi = 300)
        val scaled = IdCardComposer.computeSheetLayout(IdCardA4Config(scalePercent = 120f), dpi = 300)

        assertEquals(base.frontSlot.width * 1.2f, scaled.frontSlot.width, 0.5f)
        assertEquals(base.frontSlot.height * 1.2f, scaled.frontSlot.height, 0.5f)
        assertTrue(scaled.frontSlot.left >= 0f)
        assertTrue(scaled.frontSlot.right <= scaled.widthPx.toFloat())
        assertTrue(scaled.backSlot.bottom <= scaled.heightPx.toFloat())
    }

    @Test
    fun `expandQuadOutward expands corners outward by percent and clamps to image bounds`() {
        val w = 1000
        val h = 1000
        val quad = DocumentQuad(
            tl = PointF2(200f, 300f),
            tr = PointF2(800f, 300f),
            br = PointF2(800f, 700f),
            bl = PointF2(200f, 700f),
            confidence = 0.95f
        )

        val unchanged = IdCardComposer.expandQuadOutward(quad, 0f, w, h)
        assertEquals(200f, unchanged.tl.x, 0.01f)
        assertEquals(300f, unchanged.tl.y, 0.01f)
        assertEquals(800f, unchanged.br.x, 0.01f)
        assertEquals(700f, unchanged.br.y, 0.01f)

        // Width=600, Height=400, 1.8% => x offset ~10.8 px, y offset ~7.2 px
        val expanded = IdCardComposer.expandQuadOutward(quad, 1.8f, w, h)
        assertEquals(200f - 10.8f, expanded.tl.x, 0.5f)
        assertEquals(300f - 7.2f, expanded.tl.y, 0.5f)
        assertEquals(800f + 10.8f, expanded.tr.x, 0.5f)
        assertEquals(300f - 7.2f, expanded.tr.y, 0.5f)
        assertEquals(800f + 10.8f, expanded.br.x, 0.5f)
        assertEquals(700f + 7.2f, expanded.br.y, 0.5f)
        assertEquals(200f - 10.8f, expanded.bl.x, 0.5f)
        assertEquals(700f + 7.2f, expanded.bl.y, 0.5f)

        // Verify clamping when quad already touches edges
        val edgeQuad = DocumentQuad(
            tl = PointF2(2f, 2f),
            tr = PointF2(998f, 2f),
            br = PointF2(998f, 998f),
            bl = PointF2(2f, 998f),
            confidence = 0.9f
        )
        val clamped = IdCardComposer.expandQuadOutward(edgeQuad, 5f, w, h)
        assertEquals(0f, clamped.tl.x, 0.01f)
        assertEquals(0f, clamped.tl.y, 0.01f)
        assertEquals(999f, clamped.br.x, 0.01f)
        assertEquals(999f, clamped.br.y, 0.01f)
    }
}
