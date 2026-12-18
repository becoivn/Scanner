package com.example.docscan.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class RecentPdfItem(
    val id: String,
    val displayName: String,
    val filePath: String,
    val primaryTag: String,
    val secondaryTag: String?,
    val pageCount: Int,
    val sizeBytes: Long,
    val createdAtMs: Long
)

/**
 * Persists scanned and opened PDFs locally inside app storage so the Home dashboard
 * displays real documents with page-1 thumbnails, sizes, and page counts.
 */
object RecentPdfRepository {

    private const val DIR_NAME = "recent_pdfs"
    private const val INDEX_FILE = "recent_index.json"
    private const val MAX_ITEMS = 25

    private fun rootDir(context: Context): File = File(context.filesDir, DIR_NAME).apply { mkdirs() }
    private fun indexFile(context: Context): File = File(rootDir(context), INDEX_FILE)

    @Synchronized
    fun loadAll(context: Context): List<RecentPdfItem> {
        val file = indexFile(context)
        if (!file.exists()) return emptyList()
        return try {
            val arr = JSONArray(file.readText())
            val out = ArrayList<RecentPdfItem>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val path = obj.optString("filePath")
                val f = File(path)
                if (!f.exists() || f.length() <= 0L) continue
                out.add(
                    RecentPdfItem(
                        id = obj.optString("id"),
                        displayName = obj.optString("displayName"),
                        filePath = path,
                        primaryTag = obj.optString("primaryTag", "PDF"),
                        secondaryTag = obj.optString("secondaryTag").takeIf { it.isNotBlank() },
                        pageCount = obj.optInt("pageCount", 1).coerceAtLeast(1),
                        sizeBytes = f.length(),
                        createdAtMs = obj.optLong("createdAtMs", f.lastModified())
                    )
                )
            }
            out.sortedByDescending { it.createdAtMs }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    @Synchronized
    fun saveScannedPdf(
        context: Context,
        sourcePdfFile: File,
        isA4: Boolean,
        dpiLabel: String = "A4 · Nét",
        customDisplayName: String? = null
    ): RecentPdfItem? {
        if (!sourcePdfFile.exists()) return null
        val existingNames = loadAll(context).map { it.displayName }
        val name = customDisplayName?.takeIf { it.isNotBlank() }?.let {
            if (it.endsWith(".pdf", ignoreCase = true)) it else "$it.pdf"
        } ?: PdfNameFormatter.nextFileName(context, existingNames)
        return persistCopy(
            context = context,
            copyAction = { dest -> sourcePdfFile.copyTo(dest, overwrite = true) },
            displayName = name,
            primaryTag = if (isA4) "A4" else "PDF",
            secondaryTag = dpiLabel
        )
    }

    @Synchronized
    fun importOpenedPdf(context: Context, uri: Uri): RecentPdfItem? {
        val existingNames = loadAll(context).map { it.displayName }
        val resolvedName = resolveFileName(context, uri)
            ?.takeIf { it.isNotBlank() }
            ?: PdfNameFormatter.nextFileName(context, existingNames)
        val cleanName = if (resolvedName.endsWith(".pdf", ignoreCase = true)) resolvedName else "$resolvedName.pdf"
        return persistCopy(
            context = context,
            copyAction = { dest ->
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(dest).use { out -> input.copyTo(out) }
                } ?: error("Cannot open stream")
            },
            displayName = cleanName,
            primaryTag = "PDF gốc",
            secondaryTag = null
        )
    }

    @Synchronized
    fun delete(context: Context, id: String): List<RecentPdfItem> {
        val existing = loadAll(context)
        val kept = ArrayList<RecentPdfItem>()
        for (item in existing) {
            if (item.id == id) {
                runCatching { File(item.filePath).delete() }
            } else {
                kept.add(item)
            }
        }
        writeIndex(context, kept)
        return kept
    }

    fun renderThumbnail(pdfFile: File, maxDim: Int = 220): Bitmap? {
        if (!pdfFile.exists()) return null
        return try {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    if (renderer.pageCount <= 0) return null
                    renderer.openPage(0).use { page ->
                        val pw = max(1, page.width)
                        val ph = max(1, page.height)
                        val scale = min(2f, maxDim.toFloat() / max(pw, ph))
                        val w = max(48, (pw * scale).roundToInt())
                        val h = max(48, (ph * scale).roundToInt())
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bmp
                    }
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun formatBytes(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L -> String.format(Locale("vi", "VN"), "%.2f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(Locale("vi", "VN"), "%.0f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }

    fun formatTimestamp(ms: Long): String =
        SimpleDateFormat("dd/MM/yyyy • HH:mm", Locale.US).format(Date(ms))

    private fun persistCopy(
        context: Context,
        copyAction: (File) -> Unit,
        displayName: String,
        primaryTag: String,
        secondaryTag: String?
    ): RecentPdfItem? {
        val id = UUID.randomUUID().toString()
        val dest = File(rootDir(context), "${id}.pdf")
        return try {
            copyAction(dest)
            val pages = countPages(dest)
            if (pages <= 0) {
                dest.delete()
                return null
            }
            val item = RecentPdfItem(
                id = id,
                displayName = displayName,
                filePath = dest.absolutePath,
                primaryTag = primaryTag,
                secondaryTag = secondaryTag,
                pageCount = pages,
                sizeBytes = dest.length(),
                createdAtMs = System.currentTimeMillis()
            )
            val current = loadAll(context).toMutableList()
            current.add(0, item)
            while (current.size > MAX_ITEMS) {
                val removed = current.removeAt(current.lastIndex)
                runCatching { File(removed.filePath).delete() }
            }
            writeIndex(context, current)
            item
        } catch (_: Throwable) {
            dest.delete()
            null
        }
    }

    private fun countPages(file: File): Int {
        return try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { it.pageCount }
            }
        } catch (_: Throwable) {
            0
        }
    }

    private fun resolveFileName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeIndex(context: Context, items: List<RecentPdfItem>) {
        val arr = JSONArray()
        for (item in items) {
            val obj = JSONObject().apply {
                put("id", item.id)
                put("displayName", item.displayName)
                put("filePath", item.filePath)
                put("primaryTag", item.primaryTag)
                put("secondaryTag", item.secondaryTag ?: "")
                put("pageCount", item.pageCount)
                put("sizeBytes", item.sizeBytes)
                put("createdAtMs", item.createdAtMs)
            }
            arr.put(obj)
        }
        indexFile(context).writeText(arr.toString())
    }
}
