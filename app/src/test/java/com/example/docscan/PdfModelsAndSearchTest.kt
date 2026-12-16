package com.example.docscan

import com.example.docscan.engine.PdfTextExtractor
import com.example.docscan.model.mapRotatedNormToSource
import com.example.docscan.model.mapSourceRectToRotated
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.Deflater

class PdfModelsAndSearchTest {

    @Test
    fun `extracts and searches FlateDecode PDF content stream with bounding boxes`() {
        val content = """
            BT
            /F1 14 Tf
            72 700 Td
            (Hop dong dich vu DocScan) Tj
            0 -24 Td
            [(Tong ) -180 (gia tri: 5000)] TJ
            ET
        """.trimIndent().toByteArray(StandardCharsets.ISO_8859_1)

        val deflater = Deflater()
        deflater.setInput(content)
        deflater.finish()
        val compOut = ByteArrayOutputStream()
        val buf = ByteArray(256)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            compOut.write(buf, 0, n)
        }
        deflater.end()
        val compressed = compOut.toByteArray()

        val prefix = """
            %PDF-1.4
            1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj
            2 0 obj << /Type /Pages /Kids [3 0 R] /Count 1 >> endobj
            3 0 obj << /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R >> endobj
            4 0 obj << /Length ${compressed.size} /Filter /FlateDecode >>
            stream
        """.trimIndent() + "\n"
        val suffix = "\nendstream\nendobj\n%%EOF"

        val pdfOut = ByteArrayOutputStream()
        pdfOut.write(prefix.toByteArray(StandardCharsets.ISO_8859_1))
        pdfOut.write(compressed)
        pdfOut.write(suffix.toByteArray(StandardCharsets.ISO_8859_1))

        val pages = PdfTextExtractor.extractPagesText(pdfOut.toByteArray())
        assertEquals(1, pages.size)
        val spans = pages[0]
        assertTrue("Expected >= 2 spans, got ${spans.size}", spans.size >= 2)

        val matches = PdfTextExtractor.searchSpanMatches(spans, "docscan")
        assertEquals(1, matches.size)
        assertTrue(matches[0].left in 0.05f..0.3f)
        assertTrue(matches[0].top in 0.05f..0.25f)

        val numMatches = PdfTextExtractor.searchSpanMatches(spans, "5000")
        assertEquals(1, numMatches.size)
    }

    @Test
    fun `extracts ToUnicode CMap hex encoded PDF strings`() {
        val cmap = """
            beginbfchar
            <0001> <0041>
            <0002> <0049>
            endbfchar
        """.trimIndent()
        val pdf = """
            %PDF-1.4
            1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj
            2 0 obj << /Type /Pages /Kids [3 0 R] /Count 1 >> endobj
            3 0 obj << /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 4 0 R >> endobj
            4 0 obj << /Length 64 >>
            stream
            BT /F1 12 Tf 50 750 Td <00010002> Tj ET
            endstream
            endobj
            5 0 obj << /Length ${cmap.length} >>
            stream
            $cmap
            endstream
            endobj
            %%EOF
        """.trimIndent().toByteArray(StandardCharsets.ISO_8859_1)

        val pages = PdfTextExtractor.extractPagesText(pdf)
        assertEquals(1, pages.size)
        val hits = PdfTextExtractor.searchSpanMatches(pages[0], "AI")
        assertEquals(1, hits.size)
    }

    @Test
    fun `rotation mapping round-trips highlight coordinates across 90 180 270 degrees`() {
        val srcLeft = 0.2f
        val srcTop = 0.15f
        val srcRight = 0.6f
        val srcBottom = 0.25f

        for (rot in listOf(0, 90, 180, 270)) {
            val rotated = mapSourceRectToRotated(srcLeft, srcTop, srcRight, srcBottom, rot)
            val p1 = mapRotatedNormToSource(rotated[0], rotated[1], rot)
            val p2 = mapRotatedNormToSource(rotated[2], rotated[3], rot)
            val backL = minOf(p1.first, p2.first)
            val backT = minOf(p1.second, p2.second)
            val backR = maxOf(p1.first, p2.first)
            val backB = maxOf(p1.second, p2.second)

            assertEquals("rot=$rot left", srcLeft, backL, 1e-4f)
            assertEquals("rot=$rot top", srcTop, backT, 1e-4f)
            assertEquals("rot=$rot right", srcRight, backR, 1e-4f)
            assertEquals("rot=$rot bottom", srcBottom, backB, 1e-4f)
        }
    }
}
