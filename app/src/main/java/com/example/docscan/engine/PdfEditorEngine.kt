package com.example.docscan.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.LruCache
import com.example.docscan.model.PdfHighlight
import com.example.docscan.model.PdfPageState
import com.example.docscan.model.PdfSearchMatch
import com.example.docscan.model.PdfTextSpan
import com.example.docscan.model.PdfUndoAction
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-featured local PDF reader & editor backed by Android's PdfRenderer + PdfDocument:
 * - Page rendering with LRU bitmap cache
 * - Non-destructive per-page rotation (0/90/180/270)
 * - Highlight annotations stored in unrotated page space
 * - Page deletion with full multi-step Undo stack (highlights, rotations, deletions)
 * - Text extraction & search (PdfTextExtractor + API 35 PdfRenderer searchText reflection fallback)
 * - Multi-page PDF export with rotations & highlights flattened into output pages
 */
class PdfEditorEngine {

    private var tempFile: File? = null
    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null

    private var nextHighlightId = 1L
    private val activePages = ArrayList<PdfPageState>()
    private val undoStack = ArrayDeque<PdfUndoAction>()
    private val pageTextCache = HashMap<Int, List<PdfTextSpan>>()

    private val bitmapCache = object : LruCache<Int, Bitmap>(6) {
        override fun entryRemoved(evicted: Boolean, key: Int, oldValue: Bitmap, newValue: Bitmap?) {
            if (evicted && oldValue !== newValue && !oldValue.isRecycled) {
                oldValue.recycle()
            }
        }
    }

    var displayTitle: String = "Document.pdf"
        private set

    val pageCount: Int get() = activePages.size
    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val undoCount: Int get() = undoStack.size
    val hasSearchableText: Boolean get() = pageTextCache.values.any { it.isNotEmpty() }

    fun openFromUri(context: Context, uri: Uri, titleHint: String? = null): Boolean {
        close()
        val cacheDir = File(context.cacheDir, "pdf_work").apply { mkdirs() }
        val local = File(cacheDir, "active_doc.pdf")
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(local).use { out -> input.copyTo(out) }
            } ?: return false
            openFromFile(local, titleHint ?: uri.lastPathSegment ?: "Document.pdf", isOwnedTemp = true)
        } catch (_: Throwable) {
            close()
            false
        }
    }

    fun openFromFile(file: File, titleHint: String = file.name, isOwnedTemp: Boolean = false): Boolean {
        if (!isOwnedTemp) close()
        return try {
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val pdf = PdfRenderer(descriptor)
            val total = pdf.pageCount
            if (total <= 0) {
                pdf.close()
                descriptor.close()
                return false
            }
            tempFile = if (isOwnedTemp) file else null
            pfd = descriptor
            renderer = pdf
            displayTitle = titleHint.substringAfterLast('/').ifBlank { "Document.pdf" }

            activePages.clear()
            undoStack.clear()
            pageTextCache.clear()
            for (i in 0 until total) {
                activePages.add(PdfPageState(pageId = i.toLong() + 1L, sourcePageIndex = i))
            }

            // Index text spans for fast search across all pages
            val bytes = runCatching { file.readBytes() }.getOrNull()
            if (bytes != null) {
                val extracted = PdfTextExtractor.extractPagesText(bytes)
                extracted.forEachIndexed { idx, spans ->
                    if (idx < total) pageTextCache[idx] = spans
                }
            }
            true
        } catch (_: Throwable) {
            close()
            false
        }
    }

    fun getPageState(activeIndex: Int): PdfPageState? = activePages.getOrNull(activeIndex)

    fun getPageTextSpans(sourcePageIndex: Int): List<PdfTextSpan> = pageTextCache[sourcePageIndex].orEmpty()

    @Synchronized
    fun renderSourcePage(sourcePageIndex: Int, maxDim: Int = 1480): Bitmap? {
        bitmapCache.get(sourcePageIndex)?.takeIf { !it.isRecycled }?.let { return it }
        val r = renderer ?: return null
        if (sourcePageIndex !in 0 until r.pageCount) return null

        return r.openPage(sourcePageIndex).use { page ->
            val pw = max(1, page.width)
            val ph = max(1, page.height)
            val scale = min(2.4f, maxDim.toFloat() / max(pw, ph))
            val bmpW = max(120, (pw * scale).roundToInt())
            val bmpH = max(120, (ph * scale).roundToInt())
            val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bitmapCache.put(sourcePageIndex, bmp)
            bmp
        }
    }

    fun addHighlight(activeIndex: Int, normRect: RectF, colorArgb: Int): PdfHighlight? {
        val state = activePages.getOrNull(activeIndex) ?: return null
        val l = min(normRect.left, normRect.right).coerceIn(0f, 1f)
        val t = min(normRect.top, normRect.bottom).coerceIn(0f, 1f)
        val r = max(normRect.left, normRect.right).coerceIn(0f, 1f)
        val b = max(normRect.top, normRect.bottom).coerceIn(0f, 1f)
        if (r - l < 0.008f || b - t < 0.005f) return null

        val hl = PdfHighlight(
            id = nextHighlightId++,
            left = l,
            top = t,
            right = r,
            bottom = b,
            colorArgb = colorArgb
        )
        activePages[activeIndex] = state.copy(highlights = state.highlights + hl)
        undoStack.addLast(PdfUndoAction.AddHighlight(state.pageId, hl.id))
        return hl
    }

    fun rotatePage(activeIndex: Int, deltaDegrees: Int = 90): Int? {
        val state = activePages.getOrNull(activeIndex) ?: return null
        val prev = state.rotationDegrees
        val next = ((prev + deltaDegrees) % 360 + 360) % 360
        activePages[activeIndex] = state.copy(rotationDegrees = next)
        undoStack.addLast(PdfUndoAction.RotatePage(state.pageId, prev))
        return next
    }

    fun deletePage(activeIndex: Int): Boolean {
        if (activePages.size <= 1) return false
        val state = activePages.getOrNull(activeIndex) ?: return false
        activePages.removeAt(activeIndex)
        undoStack.addLast(PdfUndoAction.DeletePage(activeIndex, state))
        return true
    }

    /** Reverts the last action and returns the active page index that was affected. */
    fun undo(): Int? {
        val action = undoStack.removeLastOrNull() ?: return null
        return when (action) {
            is PdfUndoAction.AddHighlight -> {
                val idx = activePages.indexOfFirst { it.pageId == action.pageId }
                if (idx >= 0) {
                    val page = activePages[idx]
                    activePages[idx] = page.copy(highlights = page.highlights.filterNot { it.id == action.highlightId })
                }
                idx.takeIf { it >= 0 }
            }
            is PdfUndoAction.RotatePage -> {
                val idx = activePages.indexOfFirst { it.pageId == action.pageId }
                if (idx >= 0) {
                    activePages[idx] = activePages[idx].copy(rotationDegrees = action.previousRotation)
                }
                idx.takeIf { it >= 0 }
            }
            is PdfUndoAction.DeletePage -> {
                val insertIdx = action.deletedAtIndex.coerceIn(0, activePages.size)
                activePages.add(insertIdx, action.pageState)
                insertIdx
            }
        }
    }

    @Synchronized
    fun search(query: String): List<PdfSearchMatch> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val matches = ArrayList<PdfSearchMatch>()
        activePages.forEachIndexed { activeIdx, state ->
            var pageMatches = PdfTextExtractor.searchSpanMatches(pageTextCache[state.sourcePageIndex].orEmpty(), q)
            if (pageMatches.isEmpty() && Build.VERSION.SDK_INT >= 35) {
                pageMatches = searchApi35Fallback(state.sourcePageIndex, q)
            }
            for (span in pageMatches) {
                matches.add(PdfSearchMatch(state.pageId, activeIdx, span))
            }
        }
        return matches
    }

    /** Uses Android 15 (API 35+) PdfRenderer.Page.searchText via reflection when stream extraction yields no text. */
    private fun searchApi35Fallback(sourcePageIndex: Int, query: String): List<PdfTextSpan> {
        val r = renderer ?: return emptyList()
        return try {
            r.openPage(sourcePageIndex).use { page ->
                val pw = max(1f, page.width.toFloat())
                val ph = max(1f, page.height.toFloat())
                val searchMethod = page.javaClass.getMethod("searchText", String::class.java)
                val results = searchMethod.invoke(page, query) as? List<*> ?: return emptyList()
                val out = ArrayList<PdfTextSpan>()
                for (item in results) {
                    if (item == null) continue
                    val getBounds = item.javaClass.getMethod("getBounds")
                    val boundsList = getBounds.invoke(item) as? List<*> ?: continue
                    for (rectObj in boundsList) {
                        val rect = rectObj as? RectF ?: continue
                        out.add(
                            PdfTextSpan(
                                text = query,
                                left = (rect.left / pw).coerceIn(0f, 1f),
                                top = (rect.top / ph).coerceIn(0f, 1f),
                                right = (rect.right / pw).coerceIn(0f, 1f),
                                bottom = (rect.bottom / ph).coerceIn(0f, 1f)
                            )
                        )
                    }
                }
                out
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * Writes all active pages with applied rotations and highlights into a compact JPEG-compressed
     * PDF 1.4 stream using [FastPdfWriter] (keeps file sizes small and export fast).
     */
    @Synchronized
    fun exportEditedPdf(out: OutputStream): Boolean {
        val r = renderer ?: return false
        if (activePages.isEmpty()) return false
        val hlPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
        }
        val scratch = java.io.ByteArrayOutputStream(256 * 1024)
        val writer = FastPdfWriter.PdfStreamBuilder(java.io.BufferedOutputStream(out, 64 * 1024))
        val pageIds = ArrayList<Int>(activePages.size)

        return try {
            val catalogId = writer.allocObj()
            val pagesId = writer.allocObj()

            activePages.forEach { state ->
                r.openPage(state.sourcePageIndex).use { page ->
                    val maxDim = 2000f
                    val baseScale = min(2.4f, maxDim / max(1, max(page.width, page.height)))
                    val srcW = max(120, (page.width * baseScale).roundToInt())
                    val srcH = max(120, (page.height * baseScale).roundToInt())
                    val baseBmp = Bitmap.createBitmap(srcW, srcH, Bitmap.Config.ARGB_8888)
                    baseBmp.eraseColor(Color.WHITE)
                    page.render(baseBmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)

                    if (state.highlights.isNotEmpty()) {
                        val c = Canvas(baseBmp)
                        for (hl in state.highlights) {
                            hlPaint.color = hl.colorArgb
                            c.drawRect(
                                hl.left * srcW,
                                hl.top * srcH,
                                hl.right * srcW,
                                hl.bottom * srcH,
                                hlPaint
                            )
                        }
                    }

                    val rot = ((state.rotationDegrees % 360) + 360) % 360
                    val finalBmp = if (rot == 0) {
                        baseBmp
                    } else {
                        val m = Matrix().apply { postRotate(rot.toFloat()) }
                        Bitmap.createBitmap(baseBmp, 0, 0, srcW, srcH, m, true).also {
                            if (it !== baseBmp) baseBmp.recycle()
                        }
                    }

                    try {
                        scratch.reset()
                        if (finalBmp.compress(Bitmap.CompressFormat.JPEG, 82, scratch)) {
                            val jpeg = scratch.toByteArray()
                            val info = FastPdfWriter.parseJpegHeader(jpeg)
                            if (info != null) {
                                val pagePtW = if (rot == 90 || rot == 270) page.height.toFloat() else page.width.toFloat()
                                val pagePtH = if (rot == 90 || rot == 270) page.width.toFloat() else page.height.toFloat()
                                val colorSpace = if (info.components == 1) "/DeviceGray" else "/DeviceRGB"
                                val imgObjId = writer.allocObj()
                                val imgHeader = "<< /Type /XObject /Subtype /Image /Width ${info.width} /Height ${info.height} " +
                                    "/ColorSpace $colorSpace /BitsPerComponent 8 /Filter /DCTDecode /Length ${jpeg.size} >>\nstream\n"
                                writer.writeObjectWithStream(imgObjId, imgHeader, jpeg)

                                val content = "q\n%.3f 0 0 %.3f 0 0 cm\n/Im0 Do\nQ\n"
                                    .format(java.util.Locale.US, pagePtW, pagePtH)
                                    .toByteArray(java.nio.charset.StandardCharsets.US_ASCII)
                                val contentObjId = writer.allocObj()
                                writer.writeObjectWithStream(contentObjId, "<< /Length ${content.size} >>\nstream\n", content)

                                val pageObjId = writer.allocObj()
                                writer.writeObject(
                                    pageObjId,
                                    "<< /Type /Page /Parent $pagesId 0 R /MediaBox [0 0 %.2f %.2f] /Resources << /XObject << /Im0 $imgObjId 0 R >> >> /Contents $contentObjId 0 R >>\n"
                                        .format(java.util.Locale.US, pagePtW, pagePtH)
                                )
                                pageIds.add(pageObjId)
                            }
                        }
                    } finally {
                        if (!finalBmp.isRecycled) finalBmp.recycle()
                    }
                }
            }
            if (pageIds.isEmpty()) return false
            writer.finish(catalogId, pagesId, pageIds)
            true
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    fun close() {
        bitmapCache.evictAll()
        runCatching { renderer?.close() }
        runCatching { pfd?.close() }
        renderer = null
        pfd = null
        tempFile?.delete()
        tempFile = null
        activePages.clear()
        undoStack.clear()
        pageTextCache.clear()
    }
}
