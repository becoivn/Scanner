package com.example.docscan

import com.example.docscan.engine.PdfNameFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Calendar

class PdfNameFormatterTest {

    private fun dateAt(year: Int, monthOneBased: Int, day: Int, hour: Int, minute: Int) =
        Calendar.getInstance().apply {
            set(year, monthOneBased - 1, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.time

    @Test
    fun `format matches exact Pdf_ddMMyyyy_HHmm_NNN pattern`() {
        val d = dateAt(2026, 12, 19, 4, 22)
        assertEquals("Pdf_19122026_0422_001.pdf", PdfNameFormatter.format(d, 1))
        assertEquals("Pdf_19122026_0422_012.pdf", PdfNameFormatter.format(d, 12))
        assertEquals("Pdf_19122026_0422_105.pdf", PdfNameFormatter.format(d, 105))
        assertEquals("Pdf_19122026_0422_1200.pdf", PdfNameFormatter.format(d, 1200))
    }

    @Test
    fun `extractSequenceForDate parses only matching date`() {
        assertEquals(1, PdfNameFormatter.extractSequenceForDate("Pdf_19122026_0422_001.pdf", "19122026"))
        assertEquals(14, PdfNameFormatter.extractSequenceForDate("Pdf_19122026_2359_014.pdf", "19122026"))
        assertNull(PdfNameFormatter.extractSequenceForDate("Pdf_18122026_0422_009.pdf", "19122026"))
        assertNull(PdfNameFormatter.extractSequenceForDate("TaiLieu_20261219_0422.pdf", "19122026"))
    }

    @Test
    fun `computeNextSequence resets on new day and avoids collisions with existing files`() {
        val d = dateAt(2026, 12, 19, 4, 22)

        // Fresh start on a new day resets to 1 even if yesterday reached 7
        assertEquals(1, PdfNameFormatter.computeNextSequence("18122026", 7, emptyList(), d))

        // Same day increments stored counter
        assertEquals(8, PdfNameFormatter.computeNextSequence("19122026", 7, emptyList(), d))

        // Existing files on same day bump past highest existing sequence
        val existing = listOf(
            "Pdf_19122026_0105_003.pdf",
            "Pdf_19122026_0210_011.pdf",
            "Pdf_18122026_0900_050.pdf"
        )
        assertEquals(12, PdfNameFormatter.computeNextSequence("19122026", 7, existing, d))
        assertEquals(12, PdfNameFormatter.computeNextSequence(null, 0, existing, d))
    }

    @Test
    fun `baseNameWithoutExt removes pdf suffix case-insensitively`() {
        assertEquals("Pdf_19122026_0422_001", PdfNameFormatter.baseNameWithoutExt("Pdf_19122026_0422_001.pdf"))
        assertEquals("HopDong_2026", PdfNameFormatter.baseNameWithoutExt("  HopDong_2026.PDF  "))
        assertEquals("TaiLieu", PdfNameFormatter.baseNameWithoutExt("TaiLieu"))
    }

    @Test
    fun `sanitizeCustomFileName preserves valid names and falls back to default when blank`() {
        val defaultName = "Pdf_19122026_0422_001.pdf"
        assertEquals(defaultName, PdfNameFormatter.sanitizeCustomFileName("", defaultName))
        assertEquals(defaultName, PdfNameFormatter.sanitizeCustomFileName("   ", defaultName))
        assertEquals(defaultName, PdfNameFormatter.sanitizeCustomFileName(".pdf", defaultName))
        assertEquals("Hợp đồng lao động.pdf", PdfNameFormatter.sanitizeCustomFileName("Hợp đồng lao động", defaultName))
        assertEquals("BaoCao_Q4.pdf", PdfNameFormatter.sanitizeCustomFileName("BaoCao_Q4.pdf", defaultName))
        assertEquals("BaoCao_Q4.pdf", PdfNameFormatter.sanitizeCustomFileName("BaoCao_Q4.PDF", defaultName))
        assertEquals("File_a_b_c.pdf", PdfNameFormatter.sanitizeCustomFileName("dir/File:a*b?c", defaultName))
        assertEquals("NoDot.pdf", PdfNameFormatter.sanitizeCustomFileName("NoDot...", defaultName))
    }
}

