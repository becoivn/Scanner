package com.example.docscan.engine

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

/**
 * Generates consistent default PDF filenames matching `Pdf_ddMMyyyy_HHmm_NNN.pdf`
 * (for example: `Pdf_19122026_0422_001.pdf`), with a daily persistent sequence counter.
 */
object PdfNameFormatter {

    private const val PREFS_NAME = "docscan_pdf_naming"
    private const val KEY_DATE = "last_seq_date"
    private const val KEY_SEQ = "last_seq_number"

    private val SEQ_REGEX = Regex("^Pdf_(\\d{8})_\\d{4}_(\\d+)(?:\\.pdf)?$", RegexOption.IGNORE_CASE)

    /** Pure-JVM formatter: returns `Pdf_ddMMyyyy_HHmm_NNN.pdf`. */
    fun format(date: Date, sequence: Int): String {
        val datePart = SimpleDateFormat("ddMMyyyy", Locale.US).format(date)
        val timePart = SimpleDateFormat("HHmm", Locale.US).format(date)
        val seqPart = String.format(Locale.US, "%03d", sequence.coerceAtLeast(1))
        return "Pdf_${datePart}_${timePart}_${seqPart}.pdf"
    }

    /** Returns `ddMMyyyy` date key used to scope sequence numbers per calendar day. */
    fun dateKey(date: Date): String =
        SimpleDateFormat("ddMMyyyy", Locale.US).format(date)

    /** Extracts the numeric sequence from an existing filename if it belongs to [targetDateKey]. */
    fun extractSequenceForDate(fileName: String, targetDateKey: String): Int? {
        val match = SEQ_REGEX.matchEntire(fileName.trim()) ?: return null
        if (match.groupValues[1] != targetDateKey) return null
        return match.groupValues[2].toIntOrNull()?.takeIf { it > 0 }
    }

    /** Computes the next collision-free sequence number for [now] using [lastDate], [lastSeq], and [existingNames]. */
    fun computeNextSequence(
        lastDate: String?,
        lastSeq: Int,
        existingNames: Collection<String>,
        now: Date
    ): Int {
        val today = dateKey(now)
        var maxUsed = if (lastDate == today) lastSeq.coerceAtLeast(0) else 0
        for (name in existingNames) {
            val found = extractSequenceForDate(name, today)
            if (found != null) maxUsed = max(maxUsed, found)
        }
        return maxUsed + 1
    }

    /**
     * Atomically reserves and returns the next PDF filename (`Pdf_ddMMyyyy_HHmm_NNN.pdf`),
     * persisting the daily counter in SharedPreferences.
     */
    @Synchronized
    fun nextFileName(
        context: Context,
        existingNames: Collection<String> = emptyList(),
        now: Date = Date()
    ): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val today = dateKey(now)
        val lastDate = prefs.getString(KEY_DATE, null)
        val lastSeq = prefs.getInt(KEY_SEQ, 0)
        val nextSeq = computeNextSequence(lastDate, lastSeq, existingNames, now)
        prefs.edit()
            .putString(KEY_DATE, today)
            .putInt(KEY_SEQ, nextSeq)
            .apply()
        return format(now, nextSeq)
    }

    /** Computes the next filename without consuming/persisting the counter yet (safe for dialog prefill). */
    fun peekNextFileName(
        context: Context,
        existingNames: Collection<String> = emptyList(),
        now: Date = Date()
    ): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastDate = prefs.getString(KEY_DATE, null)
        val lastSeq = prefs.getInt(KEY_SEQ, 0)
        val nextSeq = computeNextSequence(lastDate, lastSeq, existingNames, now)
        return format(now, nextSeq)
    }

    /** Records a sequence number if [finalFileName] matches the default daily pattern. */
    @Synchronized
    fun recordUsedFileNameIfDefault(
        context: Context,
        finalFileName: String,
        now: Date = Date()
    ) {
        val today = dateKey(now)
        val seq = extractSequenceForDate(finalFileName, today) ?: return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastDate = prefs.getString(KEY_DATE, null)
        val lastSeq = if (lastDate == today) prefs.getInt(KEY_SEQ, 0) else 0
        if (seq > lastSeq || lastDate != today) {
            prefs.edit()
                .putString(KEY_DATE, today)
                .putInt(KEY_SEQ, max(lastSeq, seq))
                .apply()
        }
    }

    /** Strips `.pdf` extension so dialogs can show it separately as a fixed suffix. */
    fun baseNameWithoutExt(fileName: String): String =
        fileName.trim().removeSuffix(".pdf").removeSuffix(".PDF")

    /**
     * Sanitizes a user-typed PDF filename. Returns [defaultFileName] unchanged if input is blank
     * or becomes empty after stripping invalid filesystem characters.
     */
    fun sanitizeCustomFileName(userInput: String, defaultFileName: String): String {
        val cleaned = userInput
            .substringAfterLast('/')
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .trimEnd('.')
            .removeSuffix(".pdf")
            .removeSuffix(".PDF")
            .trim()
        if (cleaned.isBlank()) {
            return if (defaultFileName.endsWith(".pdf", ignoreCase = true)) defaultFileName else "$defaultFileName.pdf"
        }
        return "$cleaned.pdf"
    }
}
