package com.example.docscan

import com.example.docscan.engine.FastPdfWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import javax.imageio.ImageIO

class FastPdfWriterTest {

    private fun makeJpeg(width: Int, height: Int, grayscale: Boolean = false): ByteArray {
        val type = if (grayscale) BufferedImage.TYPE_BYTE_GRAY else BufferedImage.TYPE_INT_RGB
        val img = BufferedImage(width, height, type)
        val g = img.createGraphics()
        g.color = Color.WHITE
        g.fillRect(0, 0, width, height)
        g.color = if (grayscale) Color.BLACK else Color(180, 32, 32)
        g.fillRect(width / 6, height / 6, width / 2, height / 10)
        g.dispose()
        return ByteArrayOutputStream().use { baos ->
            assertTrue(ImageIO.write(img, "jpg", baos))
            baos.toByteArray()
        }
    }

    @Test
    fun `parseJpegHeader reads exact dimensions and color components`() {
        val rgbJpeg = makeJpeg(width = 320, height = 450, grayscale = false)
        val rgbInfo = FastPdfWriter.parseJpegHeader(rgbJpeg)
        assertNotNull(rgbInfo)
        assertEquals(320, rgbInfo!!.width)
        assertEquals(450, rgbInfo.height)
        assertEquals(3, rgbInfo.components)

        val grayJpeg = makeJpeg(width = 400, height = 280, grayscale = true)
        val grayInfo = FastPdfWriter.parseJpegHeader(grayJpeg)
        assertNotNull(grayInfo)
        assertEquals(400, grayInfo!!.width)
        assertEquals(280, grayInfo.height)
        assertEquals(1, grayInfo.components)

        assertNull(FastPdfWriter.parseJpegHeader(byteArrayOf(0x00, 0x01, 0x02)))
        assertNull(FastPdfWriter.parseJpegHeader(ByteArray(0)))
    }

    @Test
    fun `writeJpegByteArrays builds valid compact PDF 1_4 with DCTDecode and A4 orientation`() {
        val portrait = makeJpeg(width = 707, height = 1000, grayscale = false)
        val landscape = makeJpeg(width = 1000, height = 707, grayscale = true)

        val out = ByteArrayOutputStream()
        val ok = FastPdfWriter.writeJpegByteArrays(listOf(portrait, landscape), out, a4Page = true)
        assertTrue(ok)

        val pdfBytes = out.toByteArray()
        val pdfText = String(pdfBytes, StandardCharsets.ISO_8859_1)

        assertTrue(pdfText.startsWith("%PDF-1.4\n"))
        assertTrue(pdfText.contains("/Filter /DCTDecode"))
        assertTrue(pdfText.contains("/ColorSpace /DeviceRGB"))
        assertTrue(pdfText.contains("/ColorSpace /DeviceGray"))
        assertTrue(pdfText.contains("/Count 2"))
        assertTrue("Expected portrait A4 MediaBox", pdfText.contains("/MediaBox [0 0 595.28 841.89]"))
        assertTrue("Expected landscape A4 MediaBox", pdfText.contains("/MediaBox [0 0 841.89 595.28]"))
        assertTrue(pdfText.contains("xref\n"))
        assertTrue(pdfText.contains("startxref\n"))
        assertTrue(pdfText.trimEnd().endsWith("%%EOF"))

        // Verify startxref offset points right at "xref\n"
        val startXrefMatch = Regex("startxref\\n(\\d+)\\n%%EOF").find(pdfText)
        assertNotNull("Missing startxref footer", startXrefMatch)
        val xrefPos = startXrefMatch!!.groupValues[1].toInt()
        assertEquals("xref\n", pdfText.substring(xrefPos, xrefPos + 5))

        // Verify every in-use object offset in the xref table points to "<id> 0 obj"
        val xrefSection = pdfText.substring(xrefPos)
        val entryMatches = Regex("^(\\d{10}) 00000 n $", RegexOption.MULTILINE).findAll(xrefSection).toList()
        assertTrue("Expected at least 8 PDF objects", entryMatches.size >= 8)
        entryMatches.forEachIndexed { idx, match ->
            val objId = idx + 1
            val off = match.groupValues[1].toInt()
            val expectedPrefix = "$objId 0 obj\n"
            assertEquals("Bad xref offset for obj $objId", expectedPrefix, pdfText.substring(off, off + expectedPrefix.length))
        }

        // Verify overhead beyond raw JPEG bytes is tiny (< 4 KB)
        val rawJpegTotal = portrait.size + landscape.size
        val overhead = pdfBytes.size - rawJpegTotal
        assertTrue("PDF overhead should stay tiny, got $overhead bytes (pdf=${pdfBytes.size}, raw=$rawJpegTotal)", overhead in 100..4096)
    }
}
