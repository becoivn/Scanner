package com.example.docscan.ui

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.graphics.Color
import android.graphics.RectF
import android.net.Uri
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.R
import com.example.docscan.engine.PdfEditorEngine
import com.example.docscan.model.HighlightColor
import com.example.docscan.model.PdfSearchMatch
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ExecutorService

/**
 * Modular controller managing the full-featured PDF Reader & Editor workspace:
 * - Open & render multi-page PDFs
 * - Highlight strokes (Yellow/Green/Pink)
 * - Rotate page (90° steps)
 * - Delete page
 * - Search text with Next/Prev match navigation
 * - Multi-step Undo
 * - Save edited PDF via SAF CreateDocument & Share via FileProvider
 */
class PdfReaderController(
    private val activity: Activity,
    private val executor: ExecutorService,
    private val onClose: () -> Unit,
    private val onRequestSavePdf: (suggestedName: String) -> Unit
) {
    private val engine = PdfEditorEngine()
    val rootView: FrameLayout

    private lateinit var titleText: TextView
    private lateinit var pageIndicatorText: TextView
    private lateinit var searchToggleBtn: TextView
    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchCountText: TextView

    private lateinit var pageView: PdfPageView
    private lateinit var prevPageBtn: TextView
    private lateinit var nextPageBtn: TextView

    private lateinit var colorBar: LinearLayout
    private lateinit var yellowBtn: TextView
    private lateinit var greenBtn: TextView
    private lateinit var pinkBtn: TextView

    private lateinit var highlightBtn: TextView
    private lateinit var rotateBtn: TextView
    private lateinit var deleteBtn: TextView
    private lateinit var undoBtn: TextView
    private lateinit var saveBtn: TextView
    private lateinit var shareBtn: TextView

    private var currentPageIndex = 0
    private var highlightEnabled = false
    private var currentColor = HighlightColor.YELLOW
    private var searchMatches: List<PdfSearchMatch> = emptyList()
    private var activeMatchCursor = -1

    init {
        val density = activity.resources.displayMetrics.density
        rootView = buildUi(density)
    }

    private fun buildUi(density: Float): FrameLayout {
        val container = FrameLayout(activity).apply {
            setBackgroundColor(0xFF0E121B.toInt())
            visibility = View.GONE
        }

        val closeBtn = ScannerUiFactory.makeActionPill(activity, activity.getString(R.string.pdf_close), density).apply {
            setOnClickListener {
                closeDocument()
                onClose()
            }
        }
        titleText = TextView(activity).apply {
            textSize = 14.5f
            setTextColor(Color.WHITE)
            isSingleLine = true
            gravity = Gravity.CENTER_VERTICAL
            setPadding((8 * density).toInt(), 0, (8 * density).toInt(), 0)
        }
        searchToggleBtn = ScannerUiFactory.makeActionPill(activity, activity.getString(R.string.pdf_search), density).apply {
            setOnClickListener {
                val show = searchBar.visibility != View.VISIBLE
                searchBar.visibility = if (show) View.VISIBLE else View.GONE
                if (!show) {
                    searchMatches = emptyList()
                    activeMatchCursor = -1
                    refreshCurrentPage(resetZoom = false)
                } else {
                    searchInput.requestFocus()
                }
            }
        }
        val topHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xF0111622.toInt())
            setPadding((12 * density).toInt(), (8 * density).toInt(), (12 * density).toInt(), (8 * density).toInt())
            addView(closeBtn, LinearLayout.LayoutParams(-2, -2))
            addView(titleText, LinearLayout.LayoutParams(0, -2, 1f))
            addView(searchToggleBtn, LinearLayout.LayoutParams(-2, -2))
        }

        searchInput = EditText(activity).apply {
            hint = activity.getString(R.string.pdf_search_hint)
            setHintTextColor(0x88FFFFFF.toInt())
            setTextColor(Color.WHITE)
            textSize = 14f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = ScannerUiFactory.pillDrawable(0xCC1E2638.toInt(), 16f, density)
            setPadding((12 * density).toInt(), (8 * density).toInt(), (12 * density).toInt(), (8 * density).toInt())
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    runSearch()
                    true
                } else {
                    false
                }
            }
        }
        val searchGoBtn = ScannerUiFactory.makeActionPill(activity, "Tìm", density, 0xFF2553E8.toInt()).apply {
            setOnClickListener { runSearch() }
        }
        val prevMatchBtn = ScannerUiFactory.makeActionPill(activity, "‹", density).apply {
            setOnClickListener { stepSearchMatch(-1) }
        }
        val nextMatchBtn = ScannerUiFactory.makeActionPill(activity, "›", density).apply {
            setOnClickListener { stepSearchMatch(1) }
        }
        searchCountText = TextView(activity).apply {
            textSize = 12f
            setTextColor(0xFFDCE5FF.toInt())
            setPadding((6 * density).toInt(), 0, (6 * density).toInt(), 0)
        }
        searchBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xEE141926.toInt())
            setPadding((12 * density).toInt(), (6 * density).toInt(), (12 * density).toInt(), (8 * density).toInt())
            visibility = View.GONE
            val gap = (6 * density).toInt()
            addView(searchInput, LinearLayout.LayoutParams(0, (44 * density).toInt(), 1f).apply { marginEnd = gap })
            addView(searchGoBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(searchCountText, LinearLayout.LayoutParams(-2, -2))
            addView(prevMatchBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(nextMatchBtn, LinearLayout.LayoutParams(-2, -2))
        }

        val topStack = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(topHeader)
            addView(searchBar)
        }

        pageView = PdfPageView(activity).apply {
            contentDescription = activity.getString(R.string.desc_pdf_page)
            onHighlightCommitted = { rect -> commitHighlight(rect) }
        }

        prevPageBtn = ScannerUiFactory.makeActionPill(activity, "‹", density).apply {
            setOnClickListener { goToPage(currentPageIndex - 1) }
        }
        pageIndicatorText = TextView(activity).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            background = ScannerUiFactory.pillDrawable(0xCC111622.toInt(), 18f, density)
            setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
        }
        nextPageBtn = ScannerUiFactory.makeActionPill(activity, "›", density).apply {
            setOnClickListener { goToPage(currentPageIndex + 1) }
        }
        val pageNavRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val gap = (10 * density).toInt()
            addView(prevPageBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(pageIndicatorText, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(nextPageBtn, LinearLayout.LayoutParams(-2, -2))
        }

        yellowBtn = ScannerUiFactory.makeActionPill(activity, activity.getString(R.string.pdf_color_yellow), density, 0xCCFFB300.toInt()).apply {
            setOnClickListener { selectColor(HighlightColor.YELLOW, density) }
        }
        greenBtn = ScannerUiFactory.makeActionPill(activity, activity.getString(R.string.pdf_color_green), density, 0xCC161B26.toInt()).apply {
            setOnClickListener { selectColor(HighlightColor.GREEN, density) }
        }
        pinkBtn = ScannerUiFactory.makeActionPill(activity, activity.getString(R.string.pdf_color_pink), density, 0xCC161B26.toInt()).apply {
            setOnClickListener { selectColor(HighlightColor.PINK, density) }
        }
        colorBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            val gap = (8 * density).toInt()
            addView(yellowBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(greenBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(pinkBtn, LinearLayout.LayoutParams(-2, -2))
        }

        highlightBtn = ScannerUiFactory.makeActionPill(activity, activity.getString(R.string.pdf_highlight), density).apply {
            setOnClickListener { toggleHighlightMode(density) }
        }
        rotateBtn = ScannerUiFactory.makeActionPill(activity, activity.getString(R.string.pdf_rotate), density).apply {
            setOnClickListener { rotateCurrentPage() }
        }
        deleteBtn = ScannerUiFactory.makeActionPill(activity, activity.getString(R.string.pdf_delete_page), density, 0xCC8A2626.toInt()).apply {
            setOnClickListener { deleteCurrentPage() }
        }
        undoBtn = ScannerUiFactory.makeActionPill(activity, activity.getString(R.string.pdf_undo), density).apply {
            setOnClickListener { undoLastEdit() }
        }
        saveBtn = ScannerUiFactory.makeActionPill(activity, activity.getString(R.string.pdf_save), density, 0xFF2553E8.toInt()).apply {
            setOnClickListener {
                onRequestSavePdf(resolveCleanPdfName(engine.displayTitle))
            }
        }
        shareBtn = ScannerUiFactory.makeActionPill(activity, activity.getString(R.string.action_share), density).apply {
            setOnClickListener { shareEditedPdf() }
        }

        val toolStrip = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val gap = (8 * density).toInt()
            addView(highlightBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(rotateBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(deleteBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(undoBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(saveBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(shareBtn, LinearLayout.LayoutParams(-2, -2))
        }
        val toolScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(0xF0111622.toInt())
            setPadding((10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
            addView(toolStrip)
        }

        val bottomColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(colorBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (8 * density).toInt() })
            addView(pageNavRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (8 * density).toInt() })
            addView(toolScroll, LinearLayout.LayoutParams(-1, -2))
        }

        container.addView(pageView, FrameLayout.LayoutParams(-1, -1).apply {
            topMargin = (64 * density).toInt()
            bottomMargin = (128 * density).toInt()
        })
        container.addView(topStack, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        container.addView(bottomColumn, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        ViewCompat.setOnApplyWindowInsetsListener(container) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topStack.setPadding(0, bars.top, 0, 0)
            bottomColumn.setPadding(0, 0, 0, bars.bottom)
            insets
        }
        return container
    }

    fun openUri(uri: Uri, onResult: (Boolean) -> Unit) {
        executor.execute {
            val ok = engine.openFromUri(activity, uri)
            activity.runOnUiThread {
                if (ok) {
                    onOpened()
                } else {
                    Toast.makeText(activity, activity.getString(R.string.status_pdf_open_fail), Toast.LENGTH_SHORT).show()
                }
                onResult(ok)
            }
        }
    }

    fun openFile(file: File, titleHint: String? = null, onResult: (Boolean) -> Unit) {
        executor.execute {
            val resolvedTitle = titleHint?.takeIf { it.isNotBlank() } ?: file.name
            val ok = engine.openFromFile(file, resolvedTitle, isOwnedTemp = false)
            activity.runOnUiThread {
                if (ok) {
                    onOpened()
                } else {
                    Toast.makeText(activity, activity.getString(R.string.status_pdf_open_fail), Toast.LENGTH_SHORT).show()
                }
                onResult(ok)
            }
        }
    }

    private fun onOpened() {
        currentPageIndex = 0
        highlightEnabled = false
        pageView.highlightMode = false
        colorBar.visibility = View.GONE
        searchBar.visibility = View.GONE
        searchMatches = emptyList()
        activeMatchCursor = -1
        titleText.text = engine.displayTitle
        refreshToolStates()
        refreshCurrentPage(resetZoom = true)
    }

    fun saveEditedToUri(uri: Uri) {
        executor.execute {
            val savedName = resolveUriDisplayName(uri) ?: resolveCleanPdfName(engine.displayTitle)
            val cleanName = resolveCleanPdfName(savedName)
            val sharedDir = File(activity.cacheDir, "shared").apply { mkdirs() }
            val cacheFile = File(sharedDir, cleanName)

            val exportedOk = runCatching {
                FileOutputStream(cacheFile).use { out -> engine.exportEditedPdf(out) }
            }.getOrDefault(false)

            val savedOk = exportedOk && runCatching {
                activity.contentResolver.openOutputStream(uri)?.use { out ->
                    cacheFile.inputStream().use { input -> input.copyTo(out) }
                } ?: return@runCatching false
                true
            }.getOrDefault(false)

            val shareUri = if (savedOk) {
                runCatching {
                    FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", cacheFile)
                }.getOrNull()
            } else {
                null
            }

            activity.runOnUiThread {
                Toast.makeText(
                    activity,
                    activity.getString(if (savedOk) R.string.status_pdf_saved_ok else R.string.status_pdf_saved_fail),
                    Toast.LENGTH_SHORT
                ).show()
                if (shareUri != null) {
                    launchShareChooser(shareUri, cleanName)
                }
            }
        }
    }

    private fun shareEditedPdf() {
        executor.execute {
            val cleanName = resolveCleanPdfName(engine.displayTitle)
            val dir = File(activity.cacheDir, "shared").apply { mkdirs() }
            val file = File(dir, cleanName)
            val ok = runCatching {
                FileOutputStream(file).use { out -> engine.exportEditedPdf(out) }
            }.getOrDefault(false)
            if (!ok) {
                activity.runOnUiThread {
                    Toast.makeText(activity, activity.getString(R.string.status_pdf_saved_fail), Toast.LENGTH_SHORT).show()
                }
                return@execute
            }
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
            activity.runOnUiThread {
                launchShareChooser(uri, cleanName)
            }
        }
    }

    private fun launchShareChooser(uri: Uri, fileName: String) {
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, fileName)
            putExtra(Intent.EXTRA_SUBJECT, fileName.substringBeforeLast('.'))
            clipData = ClipData.newRawUri(fileName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        activity.startActivity(Intent.createChooser(share, activity.getString(R.string.action_share)))
    }

    private fun resolveCleanPdfName(rawName: String): String {
        val stripped = rawName
            .substringAfterLast('/')
            .trim()
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .ifBlank { "Pdf_DNScanner.pdf" }
        return if (stripped.endsWith(".pdf", ignoreCase = true)) stripped else "$stripped.pdf"
    }

    private fun resolveUriDisplayName(uri: Uri): String? {
        return runCatching {
            activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun toggleHighlightMode(density: Float) {
        highlightEnabled = !highlightEnabled
        pageView.highlightMode = highlightEnabled
        pageView.activeHighlightColor = currentColor.argb
        colorBar.visibility = if (highlightEnabled) View.VISIBLE else View.GONE
        highlightBtn.background = ScannerUiFactory.pillDrawable(
            if (highlightEnabled) 0xCCFFB300.toInt() else 0xCC161B26.toInt(),
            22f,
            density
        )
        if (highlightEnabled) {
            Toast.makeText(activity, activity.getString(R.string.pdf_highlight_hint), Toast.LENGTH_SHORT).show()
        }
    }

    private fun selectColor(color: HighlightColor, density: Float) {
        currentColor = color
        pageView.activeHighlightColor = color.argb
        yellowBtn.background = ScannerUiFactory.pillDrawable(if (color == HighlightColor.YELLOW) 0xCCFFB300.toInt() else 0xCC161B26.toInt(), 22f, density)
        greenBtn.background = ScannerUiFactory.pillDrawable(if (color == HighlightColor.GREEN) 0xCC2553E8.toInt() else 0xCC161B26.toInt(), 22f, density)
        pinkBtn.background = ScannerUiFactory.pillDrawable(if (color == HighlightColor.PINK) 0xCCEC4899.toInt() else 0xCC161B26.toInt(), 22f, density)
    }

    private fun commitHighlight(unrotatedNormRect: RectF) {
        if (engine.addHighlight(currentPageIndex, unrotatedNormRect, currentColor.argb) != null) {
            refreshToolStates()
            refreshCurrentPage(resetZoom = false)
        }
    }

    private fun rotateCurrentPage() {
        if (engine.rotatePage(currentPageIndex, 90) != null) {
            refreshToolStates()
            refreshCurrentPage(resetZoom = false)
        }
    }

    private fun deleteCurrentPage() {
        if (!engine.deletePage(currentPageIndex)) {
            Toast.makeText(activity, activity.getString(R.string.pdf_delete_last_warn), Toast.LENGTH_SHORT).show()
            return
        }
        if (currentPageIndex >= engine.pageCount) {
            currentPageIndex = (engine.pageCount - 1).coerceAtLeast(0)
        }
        searchMatches = emptyList()
        activeMatchCursor = -1
        refreshToolStates()
        refreshCurrentPage(resetZoom = true)
    }

    private fun undoLastEdit() {
        val affected = engine.undo() ?: return
        currentPageIndex = affected.coerceIn(0, (engine.pageCount - 1).coerceAtLeast(0))
        refreshToolStates()
        refreshCurrentPage(resetZoom = false)
    }

    private fun runSearch() {
        val query = searchInput.text.toString().trim()
        if (query.isEmpty()) {
            searchMatches = emptyList()
            activeMatchCursor = -1
            searchCountText.text = ""
            refreshCurrentPage(resetZoom = false)
            return
        }
        executor.execute {
            val matches = engine.search(query)
            val hasText = engine.hasSearchableText
            activity.runOnUiThread {
                searchMatches = matches
                if (matches.isEmpty()) {
                    activeMatchCursor = -1
                    searchCountText.text = "0"
                    val msg = if (!hasText) {
                        activity.getString(R.string.pdf_search_no_text)
                    } else {
                        activity.getString(R.string.pdf_search_not_found, query)
                    }
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                    refreshCurrentPage(resetZoom = false)
                } else {
                    activeMatchCursor = 0
                    val first = matches[0]
                    currentPageIndex = first.activePageIndex
                    searchCountText.text = activity.getString(R.string.pdf_search_count, 1, matches.size)
                    refreshCurrentPage(resetZoom = true)
                }
            }
        }
    }

    private fun stepSearchMatch(delta: Int) {
        if (searchMatches.isEmpty()) return
        activeMatchCursor = ((activeMatchCursor + delta) % searchMatches.size + searchMatches.size) % searchMatches.size
        val match = searchMatches[activeMatchCursor]
        searchCountText.text = activity.getString(R.string.pdf_search_count, activeMatchCursor + 1, searchMatches.size)
        val pageChanged = currentPageIndex != match.activePageIndex
        currentPageIndex = match.activePageIndex
        refreshCurrentPage(resetZoom = pageChanged)
    }

    private fun goToPage(index: Int) {
        val clamped = index.coerceIn(0, (engine.pageCount - 1).coerceAtLeast(0))
        if (clamped == currentPageIndex) return
        currentPageIndex = clamped
        refreshCurrentPage(resetZoom = true)
    }

    private fun refreshToolStates() {
        val count = engine.undoCount
        undoBtn.text = if (count > 0) {
            activity.getString(R.string.pdf_undo_count, count)
        } else {
            activity.getString(R.string.pdf_undo)
        }
        undoBtn.isEnabled = engine.canUndo
        undoBtn.alpha = if (engine.canUndo) 1f else 0.45f
    }

    private fun refreshCurrentPage(resetZoom: Boolean) {
        val total = engine.pageCount
        val state = engine.getPageState(currentPageIndex) ?: return
        val rotLabel = if (state.rotationDegrees != 0) " · ${state.rotationDegrees}°" else ""
        pageIndicatorText.text = activity.getString(R.string.pdf_page_indicator, currentPageIndex + 1, total) + rotLabel
        prevPageBtn.isEnabled = currentPageIndex > 0
        prevPageBtn.alpha = if (currentPageIndex > 0) 1f else 0.45f
        nextPageBtn.isEnabled = currentPageIndex < total - 1
        nextPageBtn.alpha = if (currentPageIndex < total - 1) 1f else 0.45f

        val pageMatches = searchMatches.filter { it.pageId == state.pageId }.map { it.span }
        val focused = searchMatches.getOrNull(activeMatchCursor)?.takeIf { it.pageId == state.pageId }?.span

        executor.execute {
            val bmp = engine.renderSourcePage(state.sourcePageIndex)
            activity.runOnUiThread {
                pageView.setPageContent(
                    bitmap = bmp,
                    rotationDeg = state.rotationDegrees,
                    pageHighlights = state.highlights,
                    matches = pageMatches,
                    activeMatch = focused,
                    resetZoom = resetZoom
                )
            }
        }
    }

    fun closeDocument() {
        pageView.clear()
        engine.close()
    }
}
