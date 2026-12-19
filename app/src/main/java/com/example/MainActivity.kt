package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.docscan.engine.BatchSessionRepository
import com.example.docscan.engine.DocumentDetector
import com.example.docscan.engine.IdCardA4Config
import com.example.docscan.engine.IdCardComposer
import com.example.docscan.engine.IdCardFaceData
import com.example.docscan.engine.IdCardSessionRepository
import com.example.docscan.engine.LiveQuadStabilizer
import com.example.docscan.engine.MotionEstimator
import com.example.docscan.engine.PdfNameFormatter
import com.example.docscan.engine.RecentPdfItem
import com.example.docscan.engine.RecentPdfRepository
import com.example.docscan.engine.ScanFilterMode
import com.example.docscan.engine.ScanImageHelper
import com.example.docscan.engine.TrackingState
import com.example.docscan.model.BatchPage
import com.example.docscan.model.CoordinateMapper
import com.example.docscan.model.CropBounds
import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.FrameMappingSpec
import com.example.docscan.model.PointF2
import com.example.docscan.model.PreviewScaleMode
import com.example.docscan.ui.BatchStudioScreen
import com.example.docscan.ui.CropAdjustView
import com.example.docscan.ui.HomeDashboardScreen
import com.example.docscan.ui.IdCardA4Screen
import com.example.docscan.ui.PdfReaderController
import com.example.docscan.ui.QuadOverlayView
import com.example.docscan.ui.ScannerUiFactory
import com.example.docscan.ui.ShutterButton
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {

    private enum class UiMode { HOME, CAMERA, CROP_ADJUST, BATCH_STUDIO, ID_CARD_STUDIO, PDF_READER }
    private enum class CameraPurpose { DOCUMENT, ID_CARD_FRONT, ID_CARD_BACK }

    private data class PinnedFrame(
        val quad: DocumentQuad,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val rotation: Int,
        val cropRect: Rect,
        val isMirrored: Boolean
    )

    private val executor = Executors.newSingleThreadExecutor()
    private val liveDetector = DocumentDetector(maxSide = 352)
    private val stillDetector = DocumentDetector(maxSide = 480)
    private val stabilizer = LiveQuadStabilizer()
    private val motionEstimator = MotionEstimator()
    private val analyzing = AtomicBoolean(false)

    private var reusableYBuffer = ByteArray(0)
    private var reusableUBuffer = ByteArray(0)
    private var reusableVBuffer = ByteArray(0)
    private var lastAnalyzeTimestampMs = 0L
    private var lastTrackingState = TrackingState.SEARCHING
    private var avgDetectMs = 0f
    private var analysisFps = 0f
    private var lastFpsWindowMs = 0L
    private var framesInWindow = 0

    @Volatile private var trackedHintQuad: DocumentQuad? = null
    @Volatile private var latestStabilizedFrame: PinnedFrame? = null
    @Volatile private var pinnedFrame: PinnedFrame? = null
    @Volatile private var framePinMode = false
    @Volatile private var autoA4Enabled = true
    @Volatile private var uiMode = UiMode.HOME
    @Volatile private var cameraPurpose = CameraPurpose.DOCUMENT
    @Volatile private var diagEnabled = false
    @Volatile private var autoCaptureEnabled = true
    @Volatile private var torchEnabled = false
    @Volatile private var isCapturing = false
    @Volatile private var cameraStarted = false

    private var activeCamera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var boundViewWidth = 0
    private var boundViewHeight = 0

    // Batch & crop state
    private data class DeletedBatchEntry(val originalIndex: Int, val page: BatchPage)
    private val batchPagesState = mutableStateOf<List<BatchPage>>(emptyList())
    private val batchSelectedIndexState = mutableIntStateOf(0)
    private val batchImportProgressState = mutableStateOf<Pair<Int, Int>?>(null)
    private val batchBusyState = mutableStateOf(false)
    private val undoDeleteCountState = mutableIntStateOf(0)
    private val pendingUndoDelete = ArrayList<DeletedBatchEntry>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val commitUndoRunnable = Runnable { commitPendingUndoDeletes() }
    private var appendOnNextPhotoPick = false
    private var editingCropPageIndex = -1
    private var editingFromBatchStudio = false
    private var editingRawBitmap: Bitmap? = null
    private var currentDefaultFilter = ScanFilterMode.ENHANCED

    // Dedicated IDcard - A4 state (isolated from standard A4 document scanning)
    private val idCardFrontState = mutableStateOf<IdCardFaceData?>(null)
    private val idCardBackState = mutableStateOf<IdCardFaceData?>(null)
    private val idCardConfigState = mutableStateOf(IdCardA4Config())
    private val idCardBusyState = mutableStateOf(false)
    private var idCardPickTargetSlot = 2 // 0=front, 1=back, 2=auto fill both
    private var editingIdCardFront: Boolean? = null

    private val recentPdfsState = mutableStateOf<List<RecentPdfItem>>(emptyList())
    private var pendingDownloadSourceFile: File? = null
    private var pendingDownloadDisplayName: String? = null

    // UI layers
    private lateinit var homeComposeView: ComposeView
    private lateinit var cameraContainer: FrameLayout
    private lateinit var previewView: PreviewView
    private lateinit var overlay: QuadOverlayView
    private lateinit var statusPill: TextView
    private lateinit var homeBackBtn: TextView
    private lateinit var autoToggle: TextView
    private lateinit var a4Toggle: TextView
    private lateinit var pinToggle: TextView
    private lateinit var flashToggle: TextView
    private lateinit var diagToggle: TextView
    private lateinit var diagPanel: TextView
    private lateinit var shutterBtn: ShutterButton
    private lateinit var pickPhotoBtn: TextView
    private lateinit var openPdfBtn: TextView
    private lateinit var savedBadgeBtn: TextView

    private lateinit var cropContainer: FrameLayout
    private lateinit var cropAdjustView: CropAdjustView
    private lateinit var batchComposeView: ComposeView
    private lateinit var idCardComposeView: ComposeView
    private lateinit var pdfReader: PdfReaderController

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            ensureCameraStarted()
        } else {
            statusPill.text = getString(R.string.status_camera_permission_needed)
            Toast.makeText(this, R.string.status_camera_permission_needed, Toast.LENGTH_SHORT).show()
        }
    }

    private val pickBatchPhotos = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (uris.isNotEmpty()) {
            importBatchPhotos(uris, appendToExisting = appendOnNextPhotoPick)
        }
        appendOnNextPhotoPick = false
    }

    private val pickIdCardPhotos = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (uris.isNotEmpty()) {
            importIdCardPhotos(uris, idCardPickTargetSlot)
        }
    }

    private val openPdfLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            executor.execute {
                val imported = RecentPdfRepository.importOpenedPdf(this, uri)
                if (imported != null) {
                    val refreshed = RecentPdfRepository.loadAll(this)
                    runOnUiThread {
                        recentPdfsState.value = refreshed
                        pdfReader.openFile(File(imported.filePath), titleHint = imported.displayName) { ok ->
                            if (ok) switchMode(UiMode.PDF_READER)
                        }
                    }
                } else {
                    runOnUiThread {
                        pdfReader.openUri(uri) { ok ->
                            if (ok) switchMode(UiMode.PDF_READER)
                        }
                    }
                }
            }
        }
    }

    private val savePdfLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        if (uri != null) {
            pdfReader.saveEditedToUri(uri)
        }
    }

    private val exportRecentPdfLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        val srcFile = pendingDownloadSourceFile
        val fallbackName = pendingDownloadDisplayName ?: srcFile?.name ?: "Pdf_DNScanner.pdf"
        pendingDownloadSourceFile = null
        pendingDownloadDisplayName = null
        if (uri != null && srcFile != null && srcFile.exists()) {
            executor.execute {
                val ok = runCatching {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        srcFile.inputStream().use { input -> input.copyTo(out) }
                    } ?: return@runCatching false
                    true
                }.getOrDefault(false)
                val resolvedName = runCatching {
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallbackName
                val shareUri = if (ok) prepareNamedPdfShareUri(srcFile, resolvedName) else null
                runOnUiThread {
                    Toast.makeText(
                        this,
                        getString(if (ok) R.string.status_pdf_saved_ok else R.string.status_pdf_saved_fail),
                        Toast.LENGTH_SHORT
                    ).show()
                    if (shareUri != null) {
                        launchPdfShareChooser(shareUri, resolvedName)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val density = resources.displayMetrics.density
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        buildHomeUi(root)
        buildCameraUi(root, density)
        buildCropUi(root, density)
        buildBatchStudioUi(root)
        buildIdCardStudioUi(root)
        pdfReader = PdfReaderController(
            activity = this,
            executor = executor,
            onClose = { switchToHome(clearBatch = false) },
            onRequestSavePdf = { suggested -> savePdfLauncher.launch(suggested) }
        )
        root.addView(pdfReader.rootView, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
        switchToHome(clearBatch = true)
        refreshRecentPdfs()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when (uiMode) {
                    UiMode.PDF_READER -> {
                        pdfReader.closeDocument()
                        switchToHome(clearBatch = false)
                    }
                    UiMode.BATCH_STUDIO -> {
                        if (batchPagesState.value.isEmpty()) {
                            switchToHome(clearBatch = true)
                        } else {
                            // Let user confirm or keep editing via UI; back from 1-tap clears only if empty
                            switchToHome(clearBatch = false)
                        }
                    }
                    UiMode.ID_CARD_STUDIO -> {
                        switchToHome(clearBatch = false)
                    }
                    UiMode.CROP_ADJUST -> cancelCropAdjust()
                    UiMode.CAMERA -> {
                        when {
                            cameraPurpose != CameraPurpose.DOCUMENT -> switchMode(UiMode.ID_CARD_STUDIO)
                            batchPagesState.value.isNotEmpty() -> switchMode(UiMode.BATCH_STUDIO)
                            else -> switchToHome(clearBatch = true)
                        }
                    }
                    UiMode.HOME -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun buildHomeUi(root: FrameLayout) {
        homeComposeView = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val density = resources.displayMetrics.density
                HomeDashboardScreen(
                    recentPdfs = recentPdfsState.value,
                    onStartCameraScan = {
                        clearBatchSession()
                        autoCaptureEnabled = true
                        autoA4Enabled = true
                        syncCameraModeToggles(density)
                        openCameraMode()
                    },
                    onPickBatchPhotos = {
                        appendOnNextPhotoPick = false
                        pickBatchPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    onOpenIdCardA4 = {
                        switchMode(UiMode.ID_CARD_STUDIO)
                    },
                    onOpenPdfPicker = {
                        openPdfLauncher.launch(arrayOf("application/pdf"))
                    },
                    onOpenRecentPdf = { item ->
                        val f = File(item.filePath)
                        if (f.exists()) {
                            pdfReader.openFile(f, titleHint = item.displayName) { ok ->
                                if (ok) switchMode(UiMode.PDF_READER)
                            }
                        } else {
                            refreshRecentPdfs()
                        }
                    },
                    onShareRecentPdf = { item ->
                        val f = File(item.filePath)
                        if (f.exists()) {
                            executor.execute {
                                val uri = prepareNamedPdfShareUri(f, item.displayName)
                                if (uri != null) {
                                    runOnUiThread { launchPdfShareChooser(uri, item.displayName) }
                                }
                            }
                        }
                    },
                    onDownloadRecentPdf = { item ->
                        pendingDownloadSourceFile = File(item.filePath)
                        pendingDownloadDisplayName = item.displayName
                        exportRecentPdfLauncher.launch(item.displayName)
                    },
                    onDeleteRecentPdf = { item ->
                        executor.execute {
                            val updated = RecentPdfRepository.delete(this@MainActivity, item.id)
                            runOnUiThread {
                                recentPdfsState.value = updated
                                Toast.makeText(this@MainActivity, R.string.home_deleted_pdf, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                )
            }
        }
        root.addView(homeComposeView, FrameLayout.LayoutParams(-1, -1))
    }

    private fun buildBatchStudioUi(root: FrameLayout) {
        batchComposeView = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                BatchStudioScreen(
                    pages = batchPagesState.value,
                    selectedIndex = batchSelectedIndexState.intValue,
                    importProgress = batchImportProgressState.value,
                    isBusy = batchBusyState.value,
                    undoDeleteCount = undoDeleteCountState.intValue,
                    onSelectPage = { idx ->
                        batchSelectedIndexState.intValue = idx.coerceIn(0, (batchPagesState.value.size - 1).coerceAtLeast(0))
                    },
                    onBack = { switchToHome(clearBatch = false) },
                    onDiscardAndExit = { switchToHome(clearBatch = true) },
                    onAddPhotos = {
                        appendOnNextPhotoPick = true
                        pickBatchPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    onAddCameraScan = { openCameraMode() },
                    onEditCorners = { idx -> openCropForBatchPage(idx, fromBatchStudio = true) },
                    onRotatePage = { idx ->
                        updateBatchPageAsync(idx) { it.copy(rotationDegrees = (it.rotationDegrees + 90) % 360) }
                    },
                    onToggleAutoFlatten = { idx ->
                        updateBatchPageAsync(idx) { it.copy(autoFlatten = !it.autoFlatten) }
                    },
                    onToggleForceA4 = { idx ->
                        updateBatchPageAsync(idx) { it.copy(forceA4 = !it.forceA4) }
                    },
                    onSelectFilter = { idx, mode ->
                        currentDefaultFilter = mode
                        updateBatchPageAsync(idx) { it.copy(filterMode = mode) }
                    },
                    onApplyFilterToAll = { mode ->
                        currentDefaultFilter = mode
                        applyFilterToAllBatchPages(mode)
                    },
                    onMovePage = { from, to -> moveBatchPage(from, to) },
                    onDeletePage = { idx -> deleteBatchPage(idx) },
                    onDeletePages = { ids -> deleteBatchPagesByIds(ids) },
                    onUndoDelete = { undoBatchDelete() },
                    onSaveSingleImage = { idx -> saveBatchPageImage(idx) },
                    defaultPdfNameProvider = { peekNextDefaultPdfName() },
                    onExportPdf = { finalName -> exportBatchToPdfReader(finalName) }
                )
            }
        }
        root.addView(batchComposeView, FrameLayout.LayoutParams(-1, -1))
    }

    private fun buildIdCardStudioUi(root: FrameLayout) {
        idCardComposeView = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                IdCardA4Screen(
                    frontFace = idCardFrontState.value,
                    backFace = idCardBackState.value,
                    config = idCardConfigState.value,
                    isBusy = idCardBusyState.value,
                    defaultPdfNameProvider = { peekNextDefaultPdfName() },
                    onBack = { switchToHome(clearBatch = false) },
                    onDiscardAndExit = {
                        clearIdCardSession()
                        switchToHome(clearBatch = false)
                    },
                    onCaptureFront = { openCameraMode(CameraPurpose.ID_CARD_FRONT) },
                    onCaptureBack = { openCameraMode(CameraPurpose.ID_CARD_BACK) },
                    onPickPhotos = { targetSlot ->
                        idCardPickTargetSlot = targetSlot
                        pickIdCardPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    onEditCorners = { isFront -> openCropForIdCard(isFront) },
                    onRotateFace = { isFront -> rotateIdCardFace(isFront) },
                    onDeleteFace = { isFront -> deleteIdCardFace(isFront) },
                    onSwapFaces = { swapIdCardFaces() },
                    onConfigChange = { nextConfig, rerenderFaces ->
                        idCardConfigState.value = nextConfig
                        if (rerenderFaces) rerenderIdCardFaces(nextConfig)
                    },
                    onExportPdf = { finalName -> exportIdCardA4ToPdf(finalName) }
                )
            }
        }
        root.addView(idCardComposeView, FrameLayout.LayoutParams(-1, -1))
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildCameraUi(root: FrameLayout, density: Float) {
        cameraContainer = FrameLayout(this)

        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            contentDescription = getString(R.string.desc_camera_preview)
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_UP) {
                    triggerTapToFocus(event.x, event.y)
                }
                true
            }
        }
        overlay = QuadOverlayView(this).apply {
            contentDescription = getString(R.string.desc_quad_overlay)
        }

        statusPill = TextView(this).apply {
            text = getString(R.string.status_prompt_paper)
            textSize = 13.5f
            setTextColor(Color.WHITE)
            background = ScannerUiFactory.pillDrawable(0xCC111622.toInt(), 20f, density)
            setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
        }

        autoToggle = ScannerUiFactory.makeActionPill(this, getString(R.string.action_auto_on), density, 0xCC2553E8.toInt()).apply {
            setOnClickListener {
                autoCaptureEnabled = !autoCaptureEnabled
                text = getString(if (autoCaptureEnabled) R.string.action_auto_on else R.string.action_auto_off)
                background = ScannerUiFactory.pillDrawable(if (autoCaptureEnabled) 0xCC2553E8.toInt() else 0xCC161B26.toInt(), 22f, density)
                if (!autoCaptureEnabled) shutterBtn.autoProgress = 0f
            }
        }

        a4Toggle = ScannerUiFactory.makeActionPill(this, getString(R.string.action_a4_on), density, 0xCC2553E8.toInt()).apply {
            setOnClickListener {
                autoA4Enabled = !autoA4Enabled
                syncA4ToggleUi(density)
            }
        }

        pinToggle = ScannerUiFactory.makeActionPill(this, getString(R.string.action_pin_off), density).apply {
            setOnClickListener { toggleFramePin(density) }
        }

        flashToggle = ScannerUiFactory.makeActionPill(this, getString(R.string.action_flash_off), density).apply {
            setOnClickListener {
                val cam = activeCamera ?: return@setOnClickListener
                if (!cam.cameraInfo.hasFlashUnit()) return@setOnClickListener
                torchEnabled = !torchEnabled
                cam.cameraControl.enableTorch(torchEnabled)
                text = getString(if (torchEnabled) R.string.action_flash_on else R.string.action_flash_off)
                background = ScannerUiFactory.pillDrawable(if (torchEnabled) 0xCCFFB300.toInt() else 0xCC161B26.toInt(), 22f, density)
            }
        }

        diagToggle = ScannerUiFactory.makeActionPill(this, getString(R.string.action_diag), density).apply {
            setOnClickListener {
                diagEnabled = !diagEnabled
                background = ScannerUiFactory.pillDrawable(if (diagEnabled) 0xCC2553E8.toInt() else 0xCC161B26.toInt(), 22f, density)
                diagPanel.visibility = if (diagEnabled) View.VISIBLE else View.GONE
            }
        }

        homeBackBtn = ScannerUiFactory.makeActionPill(this, "‹ ${getString(R.string.home_back_home)}", density).apply {
            setOnClickListener {
                when {
                    cameraPurpose != CameraPurpose.DOCUMENT -> switchMode(UiMode.ID_CARD_STUDIO)
                    batchPagesState.value.isNotEmpty() -> switchMode(UiMode.BATCH_STUDIO)
                    else -> switchToHome(clearBatch = true)
                }
            }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val controls = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                val gap = (8 * density).toInt()
                addView(homeBackBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
                addView(autoToggle, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
                addView(a4Toggle, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
                addView(pinToggle, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
                addView(flashToggle, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
                addView(diagToggle, LinearLayout.LayoutParams(-2, -2))
            }
            val controlScroll = HorizontalScrollView(this@MainActivity).apply {
                isHorizontalScrollBarEnabled = false
                addView(controls)
            }
            addView(controlScroll)
            addView(statusPill, LinearLayout.LayoutParams(-2, -2).apply { topMargin = (10 * density).toInt() })
        }

        diagPanel = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFDCE5FF.toInt())
            background = ScannerUiFactory.pillDrawable(0xD60E121B.toInt(), 12f, density)
            val pad = (10 * density).toInt()
            setPadding(pad, pad, pad, pad)
            visibility = View.GONE
        }

        pickPhotoBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.action_test_photo), density).apply {
            setOnClickListener {
                appendOnNextPhotoPick = batchPagesState.value.isNotEmpty()
                pickBatchPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        }

        openPdfBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.action_open_pdf), density, 0xCC1E2638.toInt()).apply {
            setOnClickListener {
                openPdfLauncher.launch(arrayOf("application/pdf"))
            }
        }

        val shutterSize = (76 * density).toInt()
        shutterBtn = ShutterButton(this).apply {
            contentDescription = getString(R.string.desc_shutter_button)
            setOnClickListener { captureDocument() }
        }

        savedBadgeBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.scans_count_badge, 0), density, 0xCC2553E8.toInt()).apply {
            isEnabled = false
            alpha = 0.45f
            setOnClickListener {
                if (batchPagesState.value.isNotEmpty()) {
                    switchMode(UiMode.BATCH_STUDIO)
                }
            }
        }

        val leftActions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(pickPhotoBtn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (6 * density).toInt() })
            addView(openPdfBtn, LinearLayout.LayoutParams(-1, -2))
        }

        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ScannerUiFactory.pillDrawable(0xD6111622.toInt(), 28f, density)
            setPadding((14 * density).toInt(), (10 * density).toInt(), (14 * density).toInt(), (10 * density).toInt())
            addView(leftActions, LinearLayout.LayoutParams(0, -2, 1.15f))
            addView(shutterBtn, LinearLayout.LayoutParams(shutterSize, shutterSize).apply {
                marginStart = (10 * density).toInt()
                marginEnd = (10 * density).toInt()
            })
            addView(savedBadgeBtn, LinearLayout.LayoutParams(0, -2, 0.95f))
        }

        cameraContainer.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        cameraContainer.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        cameraContainer.addView(topRow, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply {
            marginStart = (12 * density).toInt()
            marginEnd = (12 * density).toInt()
        })
        cameraContainer.addView(diagPanel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            marginStart = (12 * density).toInt()
            marginEnd = (12 * density).toInt()
        })
        cameraContainer.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            marginStart = (16 * density).toInt()
            marginEnd = (16 * density).toInt()
        })

        ViewCompat.setOnApplyWindowInsetsListener(cameraContainer) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            (topRow.layoutParams as FrameLayout.LayoutParams).topMargin = bars.top + (10 * density).toInt()
            val bottomPad = bars.bottom + (14 * density).toInt()
            (bottomBar.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottomPad
            (diagPanel.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottomPad + (108 * density).toInt()
            topRow.requestLayout()
            bottomBar.requestLayout()
            diagPanel.requestLayout()
            insets
        }

        previewView.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val vw = right - left
            val vh = bottom - top
            if (uiMode == UiMode.CAMERA && vw > 0 && vh > 0 && (vw != boundViewWidth || vh != boundViewHeight)) {
                cameraProvider?.let { provider ->
                    previewView.post {
                        if (!isFinishing && !isDestroyed && uiMode == UiMode.CAMERA) {
                            bindCameraUseCases(provider)
                        }
                    }
                }
            }
        }

        root.addView(cameraContainer, FrameLayout.LayoutParams(-1, -1))
    }

    private fun buildCropUi(root: FrameLayout, density: Float) {
        cropContainer = FrameLayout(this).apply { setBackgroundColor(0xFF0E121B.toInt()) }
        cropAdjustView = CropAdjustView(this).apply {
            contentDescription = getString(R.string.desc_crop_adjust)
        }
        val hintLabel = TextView(this).apply {
            text = getString(R.string.crop_hint)
            textSize = 13.5f
            setTextColor(Color.WHITE)
            background = ScannerUiFactory.pillDrawable(0xCC111622.toInt(), 20f, density)
            setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
        }
        val retakeBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.action_retake), density).apply {
            setOnClickListener { cancelCropAdjust() }
        }
        val applyBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.action_crop_apply), density, 0xFF2553E8.toInt()).apply {
            setOnClickListener { confirmCropAdjust() }
        }
        val cropBottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val gap = (12 * density).toInt()
            addView(retakeBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = gap })
            addView(applyBtn, LinearLayout.LayoutParams(0, -2, 1f))
        }

        cropContainer.addView(cropAdjustView, FrameLayout.LayoutParams(-1, -1))
        cropContainer.addView(hintLabel, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        cropContainer.addView(cropBottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            marginStart = (16 * density).toInt()
            marginEnd = (16 * density).toInt()
        })

        ViewCompat.setOnApplyWindowInsetsListener(cropContainer) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            (hintLabel.layoutParams as FrameLayout.LayoutParams).topMargin = bars.top + (12 * density).toInt()
            (cropBottom.layoutParams as FrameLayout.LayoutParams).bottomMargin = bars.bottom + (16 * density).toInt()
            hintLabel.requestLayout()
            cropBottom.requestLayout()
            insets
        }
        root.addView(cropContainer, FrameLayout.LayoutParams(-1, -1))
    }

    private fun switchMode(mode: UiMode) {
        uiMode = mode
        homeComposeView.visibility = if (mode == UiMode.HOME) View.VISIBLE else View.GONE
        cameraContainer.visibility = if (mode == UiMode.CAMERA) View.VISIBLE else View.GONE
        cropContainer.visibility = if (mode == UiMode.CROP_ADJUST) View.VISIBLE else View.GONE
        batchComposeView.visibility = if (mode == UiMode.BATCH_STUDIO) View.VISIBLE else View.GONE
        idCardComposeView.visibility = if (mode == UiMode.ID_CARD_STUDIO) View.VISIBLE else View.GONE
        pdfReader.rootView.visibility = if (mode == UiMode.PDF_READER) View.VISIBLE else View.GONE
    }

    private fun refreshRecentPdfs() {
        executor.execute {
            val list = RecentPdfRepository.loadAll(this)
            runOnUiThread { recentPdfsState.value = list }
        }
    }

    private fun openCameraMode(purpose: CameraPurpose = CameraPurpose.DOCUMENT) {
        cameraPurpose = purpose
        resetScannerTransientState()
        updateQueueBadge()
        val isIdMode = purpose != CameraPurpose.DOCUMENT
        a4Toggle.visibility = if (isIdMode) View.GONE else View.VISIBLE
        savedBadgeBtn.visibility = if (isIdMode) View.INVISIBLE else View.VISIBLE
        pickPhotoBtn.setOnClickListener {
            if (cameraPurpose != CameraPurpose.DOCUMENT) {
                idCardPickTargetSlot = if (cameraPurpose == CameraPurpose.ID_CARD_FRONT) 0 else 1
                pickIdCardPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            } else {
                appendOnNextPhotoPick = batchPagesState.value.isNotEmpty()
                pickBatchPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        }
        switchMode(UiMode.CAMERA)
        statusPill.text = when {
            purpose == CameraPurpose.ID_CARD_FRONT -> getString(R.string.idcard_camera_front_hint)
            purpose == CameraPurpose.ID_CARD_BACK -> getString(R.string.idcard_camera_back_hint)
            framePinMode -> getString(R.string.status_pin_waiting)
            else -> getString(R.string.status_searching)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            ensureCameraStarted()
        } else {
            permission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun ensureCameraStarted() {
        if (!cameraStarted) {
            cameraStarted = true
            startCamera()
        }
    }

    private fun clearBatchSession() {
        mainHandler.removeCallbacks(commitUndoRunnable)
        pendingUndoDelete.clear()
        undoDeleteCountState.intValue = 0
        batchPagesState.value = emptyList()
        batchSelectedIndexState.intValue = 0
        batchImportProgressState.value = null
        batchBusyState.value = false
        executor.execute { BatchSessionRepository.clearSession(this) }
    }

    private fun switchToHome(clearBatch: Boolean) {
        resetScannerTransientState()
        if (clearBatch) {
            clearBatchSession()
        }
        switchMode(UiMode.HOME)
        refreshRecentPdfs()
    }

    private fun syncCameraModeToggles(density: Float) {
        autoToggle.text = getString(if (autoCaptureEnabled) R.string.action_auto_on else R.string.action_auto_off)
        autoToggle.background = ScannerUiFactory.pillDrawable(
            if (autoCaptureEnabled) 0xCC2553E8.toInt() else 0xCC161B26.toInt(),
            22f,
            density
        )
        if (!autoCaptureEnabled) shutterBtn.autoProgress = 0f
        syncA4ToggleUi(density)
    }

    private fun syncA4ToggleUi(density: Float) {
        val label = getString(if (autoA4Enabled) R.string.action_a4_on else R.string.action_a4_off)
        val bgColor = if (autoA4Enabled) 0xCC2553E8.toInt() else 0xCC161B26.toInt()
        a4Toggle.text = label
        a4Toggle.background = ScannerUiFactory.pillDrawable(bgColor, 22f, density)
    }

    private fun toggleFramePin(density: Float) {
        framePinMode = !framePinMode
        if (framePinMode) {
            pinnedFrame = latestStabilizedFrame
            pinToggle.text = getString(R.string.action_pin_on)
            pinToggle.background = ScannerUiFactory.pillDrawable(0xCCFFB300.toInt(), 22f, density)
            pinnedFrame?.let { p ->
                overlay.update(
                    q = p.quad,
                    sourceWidth = p.sourceWidth,
                    sourceHeight = p.sourceHeight,
                    rotation = p.rotation,
                    cropRect = p.cropRect,
                    isMirrored = p.isMirrored,
                    trackingState = TrackingState.LOCKED,
                    isPinned = true
                )
                statusPill.text = getString(R.string.status_pin_locked)
            } ?: run {
                statusPill.text = getString(R.string.status_pin_waiting)
            }
        } else {
            pinnedFrame = null
            pinToggle.text = getString(R.string.action_pin_off)
            pinToggle.background = ScannerUiFactory.pillDrawable(0xCC161B26.toInt(), 22f, density)
            statusPill.text = getString(R.string.status_searching)
        }
    }

    private fun updateQueueBadge() {
        val count = batchPagesState.value.size
        savedBadgeBtn.text = getString(R.string.scans_count_badge, count)
        savedBadgeBtn.isEnabled = count > 0
        savedBadgeBtn.alpha = if (count > 0) 1f else 0.45f
    }

    private fun resetScannerTransientState() {
        isCapturing = false
        shutterBtn.autoProgress = 0f
        stabilizer.reset()
        motionEstimator.reset()
        lastAnalyzeTimestampMs = 0L
        trackedHintQuad = null
        latestStabilizedFrame = null
        pinnedFrame = null
        overlay.update(null, 0, 0)
        cropAdjustView.clear()
        editingRawBitmap?.recycle()
        editingRawBitmap = null
    }

    private fun triggerTapToFocus(x: Float, y: Float) {
        val cam = activeCamera ?: return
        val point = previewView.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        cam.cameraControl.startFocusAndMetering(action)
        overlay.showFocusRing(x, y)
    }

    private fun captureDocument() {
        if (isCapturing || uiMode != UiMode.CAMERA) return
        val capture = imageCapture ?: return
        val isPinnedSnap = framePinMode && pinnedFrame != null
        val liveSnap = (if (framePinMode) pinnedFrame else null) ?: latestStabilizedFrame
        isCapturing = true
        statusPill.text = getString(R.string.status_capturing)

        capture.takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try {
                    val bmp = ScanImageHelper.imageProxyToBitmap(image, maxDim = 2400)
                    image.close()
                    if (bmp == null) {
                        onCaptureFailedUi()
                        return
                    }
                    try {
                        val mappedLiveQuad = liveSnap?.let { snap ->
                            CoordinateMapper.mapAnalysisQuadToBitmap(
                                quad = snap.quad,
                                frameWidth = snap.sourceWidth,
                                frameHeight = snap.sourceHeight,
                                cropBounds = CropBounds(
                                    snap.cropRect.left,
                                    snap.cropRect.top,
                                    snap.cropRect.right,
                                    snap.cropRect.bottom
                                ),
                                rotationDegrees = snap.rotation,
                                bitmapWidth = bmp.width,
                                bitmapHeight = bmp.height
                            )
                        }

                        val stillQuad = if (isPinnedSnap) {
                            null
                        } else {
                            // Fast 480px scaled YUV avoids converting millions of pixels for edge detection
                            val yuv = ScanImageHelper.bitmapToYuv420Scaled(bmp, maxDim = 480)
                            val invS = 1f / yuv.scaleToSource
                            val prevScaled = mappedLiveQuad?.let { q ->
                                DocumentQuad(
                                    tl = PointF2(q.tl.x * invS, q.tl.y * invS),
                                    tr = PointF2(q.tr.x * invS, q.tr.y * invS),
                                    br = PointF2(q.br.x * invS, q.br.y * invS),
                                    bl = PointF2(q.bl.x * invS, q.bl.y * invS),
                                    confidence = q.confidence,
                                    sideScores = q.sideScores
                                )
                            }
                            stillDetector.detect(
                                y = yuv.y,
                                width = yuv.width,
                                height = yuv.height,
                                rowStride = yuv.width,
                                u = yuv.u,
                                v = yuv.v,
                                uvRowStride = yuv.uvRowStride,
                                uvPixelStride = 1,
                                previousQuad = prevScaled
                            )?.quad?.let { q ->
                                val s = yuv.scaleToSource
                                if (s == 1f) q else DocumentQuad(
                                    tl = PointF2(q.tl.x * s, q.tl.y * s),
                                    tr = PointF2(q.tr.x * s, q.tr.y * s),
                                    br = PointF2(q.br.x * s, q.br.y * s),
                                    bl = PointF2(q.bl.x * s, q.bl.y * s),
                                    confidence = q.confidence,
                                    sideScores = q.sideScores
                                )
                            }
                        }

                        val detected = CoordinateMapper.chooseCaptureQuad(
                            mappedLiveQuad = mappedLiveQuad,
                            stillQuad = stillQuad,
                            bitmapWidth = bmp.width,
                            bitmapHeight = bmp.height,
                            isPinned = isPinnedSnap
                        )

                        val activePurpose = cameraPurpose
                        if (activePurpose != CameraPurpose.DOCUMENT) {
                            val face = IdCardSessionRepository.createFaceFromBitmap(
                                context = this@MainActivity,
                                rawBmp = bmp,
                                detectedQuad = detected,
                                config = idCardConfigState.value
                            )
                            runOnUiThread {
                                if (isFinishing || isDestroyed || face == null) {
                                    onCaptureFailedUi()
                                    return@runOnUiThread
                                }
                                isCapturing = false
                                shutterBtn.autoProgress = 0f
                                if (activePurpose == CameraPurpose.ID_CARD_FRONT) {
                                    val old = idCardFrontState.value
                                    idCardFrontState.value = face
                                    executor.execute { IdCardSessionRepository.deleteFace(old) }
                                    val msgRes = if (idCardBackState.value == null) {
                                        R.string.idcard_toast_front_saved
                                    } else {
                                        R.string.idcard_both_ready_hint
                                    }
                                    Toast.makeText(this@MainActivity, getString(msgRes), Toast.LENGTH_SHORT).show()
                                    switchMode(UiMode.ID_CARD_STUDIO)
                                } else {
                                    val old = idCardBackState.value
                                    idCardBackState.value = face
                                    executor.execute { IdCardSessionRepository.deleteFace(old) }
                                    Toast.makeText(
                                        this@MainActivity,
                                        getString(R.string.idcard_toast_back_saved),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    switchMode(UiMode.ID_CARD_STUDIO)
                                }
                            }
                        } else {
                            val createdPage = BatchSessionRepository.createPageFromBitmap(
                                context = this@MainActivity,
                                rawBmp = bmp,
                                detectedQuad = detected,
                                defaultFilter = currentDefaultFilter,
                                autoFlatten = true,
                                forceA4 = autoA4Enabled
                            )

                            runOnUiThread {
                                if (isFinishing || isDestroyed || createdPage == null) {
                                    onCaptureFailedUi()
                                    return@runOnUiThread
                                }
                                val updated = batchPagesState.value + createdPage
                                batchPagesState.value = updated
                                batchSelectedIndexState.intValue = updated.lastIndex
                                editingFromBatchStudio = true
                                updateQueueBadge()
                                isCapturing = false
                                shutterBtn.autoProgress = 0f
                                switchMode(UiMode.BATCH_STUDIO)
                            }
                        }
                    } finally {
                        if (!bmp.isRecycled) bmp.recycle()
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Capture processing error", t)
                    image.close()
                    onCaptureFailedUi()
                }
            }

            override fun onError(exception: ImageCaptureException) {
                Log.w(TAG, "ImageCapture failed", exception)
                onCaptureFailedUi()
            }
        })
    }

    private fun onCaptureFailedUi() {
        runOnUiThread {
            isCapturing = false
            shutterBtn.autoProgress = 0f
            statusPill.text = getString(R.string.status_capture_failed)
        }
    }

    private fun importBatchPhotos(uris: List<Uri>, appendToExisting: Boolean) {
        if (uris.isEmpty()) return
        if (!appendToExisting) {
            batchPagesState.value = emptyList()
            batchSelectedIndexState.intValue = 0
        }
        batchImportProgressState.value = 0 to uris.size
        switchMode(UiMode.BATCH_STUDIO)

        executor.execute {
            if (!appendToExisting) {
                BatchSessionRepository.clearSession(this)
            }
            val filterToUse = currentDefaultFilter
            val useA4 = autoA4Enabled
            val total = uris.size
            val startingSize = batchPagesState.value.size

            uris.forEachIndexed { idx, uri ->
                val page = runCatching {
                    BatchSessionRepository.createPageFromUri(
                        context = this,
                        uri = uri,
                        detector = stillDetector,
                        defaultFilter = filterToUse,
                        autoFlatten = true,
                        forceA4 = useA4
                    )
                }.getOrNull()

                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (page != null) {
                        val nextList = batchPagesState.value + page
                        batchPagesState.value = nextList
                        if (startingSize == 0 && idx == 0) {
                            batchSelectedIndexState.intValue = 0
                        }
                        updateQueueBadge()
                    }
                    batchImportProgressState.value = (idx + 1) to total
                }
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                batchImportProgressState.value = null
                if (batchPagesState.value.isEmpty()) {
                    Toast.makeText(this, R.string.status_capture_failed, Toast.LENGTH_SHORT).show()
                    switchToHome(clearBatch = true)
                }
            }
        }
    }

    private fun openCropForBatchPage(index: Int, fromBatchStudio: Boolean) {
        val page = batchPagesState.value.getOrNull(index) ?: return
        editingIdCardFront = null
        batchBusyState.value = true
        executor.execute {
            val raw = BatchSessionRepository.loadRawBitmap(page)
            runOnUiThread {
                batchBusyState.value = false
                if (raw == null || isFinishing || isDestroyed) return@runOnUiThread
                editingCropPageIndex = index
                editingFromBatchStudio = fromBatchStudio
                editingRawBitmap?.recycle()
                editingRawBitmap = raw
                cropAdjustView.setImageAndQuad(raw, page.quad)
                switchMode(UiMode.CROP_ADJUST)
            }
        }
    }

    private fun openCropForIdCard(isFront: Boolean) {
        val face = if (isFront) idCardFrontState.value else idCardBackState.value
        face ?: return
        idCardBusyState.value = true
        executor.execute {
            val raw = IdCardSessionRepository.loadRawBitmap(face)
            runOnUiThread {
                idCardBusyState.value = false
                if (raw == null || isFinishing || isDestroyed) return@runOnUiThread
                editingIdCardFront = isFront
                editingRawBitmap?.recycle()
                editingRawBitmap = raw
                cropAdjustView.setImageAndQuad(raw, face.quad)
                switchMode(UiMode.CROP_ADJUST)
            }
        }
    }

    private fun confirmCropAdjust() {
        val quad = cropAdjustView.currentQuad()
        cropAdjustView.clear()
        editingRawBitmap?.recycle()
        editingRawBitmap = null

        val idCardSlot = editingIdCardFront
        if (idCardSlot != null) {
            editingIdCardFront = null
            val existing = if (idCardSlot) idCardFrontState.value else idCardBackState.value
            if (existing == null) {
                switchMode(UiMode.ID_CARD_STUDIO)
                return
            }
            idCardBusyState.value = true
            switchMode(UiMode.ID_CARD_STUDIO)
            val cfg = idCardConfigState.value
            executor.execute {
                val updated = IdCardSessionRepository.rerenderFace(existing.copy(quad = quad), cfg)
                runOnUiThread {
                    idCardBusyState.value = false
                    if (idCardSlot) idCardFrontState.value = updated else idCardBackState.value = updated
                }
            }
            return
        }

        val idx = editingCropPageIndex
        val list = batchPagesState.value
        if (idx !in list.indices) {
            switchMode(UiMode.BATCH_STUDIO)
            return
        }
        batchBusyState.value = true
        val target = list[idx].copy(quad = quad, autoFlatten = true)
        switchMode(UiMode.BATCH_STUDIO)
        executor.execute {
            val rerendered = BatchSessionRepository.rerenderPage(target)
            runOnUiThread {
                batchBusyState.value = false
                val curr = batchPagesState.value.toMutableList()
                if (idx in curr.indices && curr[idx].id == rerendered.id) {
                    curr[idx] = rerendered
                    batchPagesState.value = curr
                    batchSelectedIndexState.intValue = idx
                }
            }
        }
    }

    private fun cancelCropAdjust() {
        cropAdjustView.clear()
        editingRawBitmap?.recycle()
        editingRawBitmap = null
        if (editingIdCardFront != null) {
            editingIdCardFront = null
            switchMode(UiMode.ID_CARD_STUDIO)
            return
        }
        val idx = editingCropPageIndex
        if (!editingFromBatchStudio && idx in batchPagesState.value.indices) {
            // Cancelled fresh camera shot: remove that unconfirmed page and go back to camera
            val removed = batchPagesState.value[idx]
            val remaining = batchPagesState.value.toMutableList().apply { removeAt(idx) }
            batchPagesState.value = remaining
            batchSelectedIndexState.intValue = remaining.lastIndex.coerceAtLeast(0)
            updateQueueBadge()
            executor.execute { BatchSessionRepository.deletePageFiles(removed) }
            openCameraMode()
        } else {
            switchMode(UiMode.BATCH_STUDIO)
        }
    }

    private fun updateBatchPageAsync(index: Int, transform: (BatchPage) -> BatchPage) {
        val currentList = batchPagesState.value
        val existing = currentList.getOrNull(index) ?: return
        val updatedMeta = transform(existing)
        batchBusyState.value = true
        executor.execute {
            val rendered = BatchSessionRepository.rerenderPage(updatedMeta)
            runOnUiThread {
                batchBusyState.value = false
                val mut = batchPagesState.value.toMutableList()
                val matchIdx = mut.indexOfFirst { it.id == rendered.id }
                if (matchIdx >= 0) {
                    mut[matchIdx] = rendered
                    batchPagesState.value = mut
                }
            }
        }
    }

    private fun applyFilterToAllBatchPages(mode: ScanFilterMode) {
        val snapshot = batchPagesState.value
        if (snapshot.isEmpty()) return
        val total = snapshot.size
        batchImportProgressState.value = 0 to total
        executor.execute {
            val updatedList = ArrayList<BatchPage>(total)
            snapshot.forEachIndexed { idx, page ->
                val next = if (page.filterMode == mode) {
                    page
                } else {
                    BatchSessionRepository.rerenderPage(page.copy(filterMode = mode))
                }
                updatedList.add(next)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        batchImportProgressState.value = (idx + 1) to total
                    }
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                batchPagesState.value = updatedList
                batchImportProgressState.value = null
                Toast.makeText(this, getString(R.string.filter_applied_all, total), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun moveBatchPage(from: Int, to: Int) {
        val list = batchPagesState.value.toMutableList()
        if (from !in list.indices || to !in list.indices || from == to) return
        val item = list.removeAt(from)
        list.add(to, item)
        batchPagesState.value = list
        batchSelectedIndexState.intValue = to
    }

    private fun deleteBatchPage(index: Int) {
        val page = batchPagesState.value.getOrNull(index) ?: return
        deleteBatchPagesByIds(setOf(page.id))
    }

    private fun deleteBatchPagesByIds(ids: Set<String>) {
        if (ids.isEmpty()) return
        val current = batchPagesState.value
        val removedEntries = ArrayList<DeletedBatchEntry>()
        val remaining = ArrayList<BatchPage>(current.size)
        current.forEachIndexed { idx, page ->
            if (page.id in ids) {
                removedEntries.add(DeletedBatchEntry(idx, page))
            } else {
                remaining.add(page)
            }
        }
        if (removedEntries.isEmpty()) return

        // Flush any previous undo buffer permanently before recording this deletion
        commitPendingUndoDeletes()

        batchPagesState.value = remaining
        if (remaining.isEmpty()) {
            batchSelectedIndexState.intValue = 0
            updateQueueBadge()
            val filesToRemove = removedEntries.map { it.page }
            executor.execute { filesToRemove.forEach { BatchSessionRepository.deletePageFiles(it) } }
            Toast.makeText(this, R.string.batch_deleted_retake, Toast.LENGTH_SHORT).show()
            openCameraMode()
            return
        }

        val firstRemovedIdx = removedEntries.minOf { it.originalIndex }
        batchSelectedIndexState.intValue = firstRemovedIdx.coerceIn(0, remaining.lastIndex)
        updateQueueBadge()

        pendingUndoDelete.addAll(removedEntries)
        undoDeleteCountState.intValue = removedEntries.size
        mainHandler.removeCallbacks(commitUndoRunnable)
        mainHandler.postDelayed(commitUndoRunnable, 4500L)
    }

    private fun undoBatchDelete() {
        mainHandler.removeCallbacks(commitUndoRunnable)
        if (pendingUndoDelete.isEmpty()) {
            undoDeleteCountState.intValue = 0
            return
        }
        val restored = batchPagesState.value.toMutableList()
        val sorted = pendingUndoDelete.sortedBy { it.originalIndex }
        var firstIdx = 0
        sorted.forEachIndexed { i, entry ->
            val insertAt = entry.originalIndex.coerceIn(0, restored.size)
            if (i == 0) firstIdx = insertAt
            restored.add(insertAt, entry.page)
        }
        pendingUndoDelete.clear()
        undoDeleteCountState.intValue = 0
        batchPagesState.value = restored
        batchSelectedIndexState.intValue = firstIdx.coerceIn(0, restored.lastIndex)
        updateQueueBadge()
    }

    private fun commitPendingUndoDeletes() {
        mainHandler.removeCallbacks(commitUndoRunnable)
        if (pendingUndoDelete.isEmpty()) {
            undoDeleteCountState.intValue = 0
            return
        }
        val snapshot = pendingUndoDelete.map { it.page }
        pendingUndoDelete.clear()
        undoDeleteCountState.intValue = 0
        executor.execute { snapshot.forEach { BatchSessionRepository.deletePageFiles(it) } }
    }

    private fun saveBatchPageImage(index: Int) {
        val page = batchPagesState.value.getOrNull(index) ?: return
        batchBusyState.value = true
        executor.execute {
            val bmp = BitmapFactory.decodeFile(page.processedImagePath)
            val ok = if (bmp != null) {
                try {
                    ScanImageHelper.saveScan(this, bmp)
                } finally {
                    bmp.recycle()
                }
            } else {
                false
            }
            runOnUiThread {
                batchBusyState.value = false
                Toast.makeText(
                    this,
                    getString(if (ok) R.string.status_saved_ok else R.string.status_saved_fail),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun peekNextDefaultPdfName(): String {
        val existingNames = RecentPdfRepository.loadAll(this).map { it.displayName }
        return PdfNameFormatter.peekNextFileName(this, existingNames)
    }

    private fun exportBatchToPdfReader(requestedFileName: String) {
        commitPendingUndoDeletes()
        val pages = batchPagesState.value
        if (pages.isEmpty()) return
        val activePage = pages.getOrNull(batchSelectedIndexState.intValue) ?: pages.first()
        val useA4 = activePage.forceA4
        val files = pages.map { File(it.processedImagePath) }
        batchBusyState.value = true

        executor.execute {
            val existingNames = RecentPdfRepository.loadAll(this).map { it.displayName }
            val fallbackName = PdfNameFormatter.peekNextFileName(this, existingNames)
            val pdfFileName = PdfNameFormatter.sanitizeCustomFileName(requestedFileName, fallbackName)
            PdfNameFormatter.recordUsedFileNameIfDefault(this, pdfFileName)
            val cacheFile = ScanImageHelper.saveImageFilesPdfToCache(
                context = this,
                imageFiles = files,
                a4Page = useA4,
                fileName = pdfFileName
            )
            if (cacheFile == null) {
                runOnUiThread {
                    batchBusyState.value = false
                    Toast.makeText(this, getString(R.string.status_pdf_saved_fail), Toast.LENGTH_SHORT).show()
                }
                return@execute
            }
            val savedItem = RecentPdfRepository.saveScannedPdf(
                context = this,
                sourcePdfFile = cacheFile,
                isA4 = useA4,
                dpiLabel = "A4 · Nét",
                customDisplayName = pdfFileName
            )
            val updatedList = RecentPdfRepository.loadAll(this)
            val targetFile = savedItem?.let { File(it.filePath) } ?: cacheFile
            BatchSessionRepository.clearSession(this)

            runOnUiThread {
                batchBusyState.value = false
                recentPdfsState.value = updatedList
                batchPagesState.value = emptyList()
                batchSelectedIndexState.intValue = 0
                updateQueueBadge()
                pdfReader.openFile(targetFile, titleHint = pdfFileName) { ok ->
                    if (ok) {
                        switchMode(UiMode.PDF_READER)
                    }
                }
            }
        }
    }

    // --- Dedicated IDcard - A4 actions ---

    private fun clearIdCardSession() {
        idCardFrontState.value = null
        idCardBackState.value = null
        idCardBusyState.value = false
        executor.execute { IdCardSessionRepository.clear(this) }
    }

    private fun importIdCardPhotos(uris: List<Uri>, targetSlot: Int) {
        if (uris.isEmpty()) return
        idCardBusyState.value = true
        val cfg = idCardConfigState.value
        switchMode(UiMode.ID_CARD_STUDIO)
        executor.execute {
            val first = IdCardSessionRepository.createFaceFromUri(this, uris[0], stillDetector, cfg)
            val second = if (uris.size >= 2) {
                IdCardSessionRepository.createFaceFromUri(this, uris[1], stillDetector, cfg)
            } else {
                null
            }
            runOnUiThread {
                idCardBusyState.value = false
                when (targetSlot) {
                    0 -> if (first != null) {
                        val old = idCardFrontState.value
                        idCardFrontState.value = first
                        executor.execute { IdCardSessionRepository.deleteFace(old) }
                    }
                    1 -> if (first != null) {
                        val old = idCardBackState.value
                        idCardBackState.value = first
                        executor.execute { IdCardSessionRepository.deleteFace(old) }
                    }
                    else -> {
                        if (first != null) {
                            val old = idCardFrontState.value
                            idCardFrontState.value = first
                            executor.execute { IdCardSessionRepository.deleteFace(old) }
                        }
                        if (second != null) {
                            val old = idCardBackState.value
                            idCardBackState.value = second
                            executor.execute { IdCardSessionRepository.deleteFace(old) }
                        }
                    }
                }
            }
        }
    }

    private fun rotateIdCardFace(isFront: Boolean) {
        val existing = if (isFront) idCardFrontState.value else idCardBackState.value
        existing ?: return
        idCardBusyState.value = true
        val cfg = idCardConfigState.value
        executor.execute {
            val updated = IdCardSessionRepository.rerenderFace(
                existing.copy(rotationDegrees = (existing.rotationDegrees + 90) % 360),
                cfg
            )
            runOnUiThread {
                idCardBusyState.value = false
                if (isFront) idCardFrontState.value = updated else idCardBackState.value = updated
            }
        }
    }

    private fun deleteIdCardFace(isFront: Boolean) {
        val old = if (isFront) idCardFrontState.value else idCardBackState.value
        if (isFront) idCardFrontState.value = null else idCardBackState.value = null
        executor.execute { IdCardSessionRepository.deleteFace(old) }
    }

    private fun swapIdCardFaces() {
        val f = idCardFrontState.value
        val b = idCardBackState.value
        idCardFrontState.value = b
        idCardBackState.value = f
    }

    private fun rerenderIdCardFaces(cfg: IdCardA4Config) {
        val f = idCardFrontState.value
        val b = idCardBackState.value
        if (f == null && b == null) return
        idCardBusyState.value = true
        executor.execute {
            val nf = f?.let { IdCardSessionRepository.rerenderFace(it, cfg) }
            val nb = b?.let { IdCardSessionRepository.rerenderFace(it, cfg) }
            runOnUiThread {
                idCardBusyState.value = false
                if (nf != null && idCardFrontState.value?.id == nf.id) idCardFrontState.value = nf
                if (nb != null && idCardBackState.value?.id == nb.id) idCardBackState.value = nb
            }
        }
    }

    private fun exportIdCardA4ToPdf(requestedFileName: String) {
        val front = idCardFrontState.value
        val back = idCardBackState.value
        if (front == null && back == null) {
            Toast.makeText(this, R.string.idcard_need_one_face, Toast.LENGTH_SHORT).show()
            return
        }
        val cfg = idCardConfigState.value
        idCardBusyState.value = true
        executor.execute {
            val fBmp = IdCardSessionRepository.loadProcessedBitmap(front)
            val bBmp = IdCardSessionRepository.loadProcessedBitmap(back)
            val sheetBmp = try {
                IdCardComposer.composeA4Sheet(
                    frontBmp = fBmp,
                    backBmp = bBmp,
                    config = cfg,
                    dpi = 300,
                    drawEmptyPlaceholders = false
                )
            } finally {
                if (fBmp != null && !fBmp.isRecycled) fBmp.recycle()
                if (bBmp != null && !bBmp.isRecycled) bBmp.recycle()
            }
            val existingNames = RecentPdfRepository.loadAll(this).map { it.displayName }
            val fallbackName = PdfNameFormatter.peekNextFileName(this, existingNames)
            val pdfFileName = PdfNameFormatter.sanitizeCustomFileName(requestedFileName, fallbackName)
            PdfNameFormatter.recordUsedFileNameIfDefault(this, pdfFileName)

            val cacheFile = try {
                ScanImageHelper.saveScanPdfToCache(
                    context = this,
                    bitmaps = listOf(sheetBmp),
                    a4Page = true,
                    fileName = pdfFileName
                )
            } finally {
                if (!sheetBmp.isRecycled) sheetBmp.recycle()
            }
            if (cacheFile == null) {
                runOnUiThread {
                    idCardBusyState.value = false
                    Toast.makeText(this, R.string.status_pdf_saved_fail, Toast.LENGTH_SHORT).show()
                }
                return@execute
            }
            val savedItem = RecentPdfRepository.saveScannedPdf(
                context = this,
                sourcePdfFile = cacheFile,
                isA4 = true,
                dpiLabel = "IDcard · 300 DPI",
                customDisplayName = pdfFileName
            )
            val updatedList = RecentPdfRepository.loadAll(this)
            val targetFile = savedItem?.let { File(it.filePath) } ?: cacheFile
            IdCardSessionRepository.clear(this)

            runOnUiThread {
                idCardBusyState.value = false
                recentPdfsState.value = updatedList
                idCardFrontState.value = null
                idCardBackState.value = null
                pdfReader.openFile(targetFile, titleHint = pdfFileName) { ok ->
                    if (ok) {
                        switchMode(UiMode.PDF_READER)
                    }
                }
            }
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (isFinishing || isDestroyed) return@addListener
            try {
                val provider = future.get()
                cameraProvider = provider
                previewView.post {
                    if (!isFinishing && !isDestroyed) bindCameraUseCases(provider)
                }
            } catch (e: Exception) {
                Log.e(TAG, "CameraProvider initialization failed", e)
                statusPill.text = getString(R.string.status_camera_error, e.message ?: "unknown")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCameraUseCases(provider: ProcessCameraProvider) {
        val preview = Preview.Builder().build().also {
            it.surfaceProvider = previewView.surfaceProvider
        }

        val captureSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .build()
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(captureSelector)
            .build()
        imageCapture = capture

        val analysisSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
            )
            .build()
        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setResolutionSelector(analysisSelector)
            .build()

        val hasBack = runCatching { provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) }.getOrDefault(false)
        val cameraSelector = if (hasBack) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        val isMirrored = !hasBack

        analysis.setAnalyzer(executor) { image ->
            if (uiMode != UiMode.CAMERA || isCapturing || !analyzing.compareAndSet(false, true)) {
                image.close()
                return@setAnalyzer
            }
            try {
                val nowMs = SystemClock.elapsedRealtime()
                framesInWindow++
                if (lastFpsWindowMs == 0L) {
                    lastFpsWindowMs = nowMs
                } else if (nowMs - lastFpsWindowMs >= 1000L) {
                    analysisFps = framesInWindow * 1000f / (nowMs - lastFpsWindowMs)
                    framesInWindow = 0
                    lastFpsWindowMs = nowMs
                }

                val w = image.width
                val h = image.height
                val cropCopy = Rect(image.cropRect)
                val rotation = image.imageInfo.rotationDegrees

                val activePin = if (framePinMode) pinnedFrame else null
                if (activePin != null) {
                    lastAnalyzeTimestampMs = 0L
                    runOnUiThread {
                        if (isFinishing || isDestroyed || uiMode != UiMode.CAMERA || isCapturing) return@runOnUiThread
                        overlay.update(
                            q = activePin.quad,
                            sourceWidth = activePin.sourceWidth,
                            sourceHeight = activePin.sourceHeight,
                            rotation = activePin.rotation,
                            cropRect = activePin.cropRect,
                            isMirrored = activePin.isMirrored,
                            trackingState = TrackingState.LOCKED,
                            isPinned = true
                        )
                        shutterBtn.isLocked = true
                        shutterBtn.autoProgress = 0f
                        statusPill.text = getString(R.string.status_pin_locked)
                    }
                    return@setAnalyzer
                }

                val plane = image.planes[0]
                val buffer = plane.buffer
                buffer.rewind()
                val remaining = buffer.remaining()
                if (reusableYBuffer.size < remaining) reusableYBuffer = ByteArray(remaining)
                buffer.get(reusableYBuffer, 0, remaining)

                var uPlaneData: ByteArray? = null
                var vPlaneData: ByteArray? = null
                var uvRowStride = 0
                var uvPixelStride = 1
                if (image.planes.size >= 3) {
                    val uPlane = image.planes[1]
                    val vPlane = image.planes[2]
                    if (uPlane.rowStride == vPlane.rowStride && uPlane.pixelStride == vPlane.pixelStride) {
                        val uBuf = uPlane.buffer
                        val vBuf = vPlane.buffer
                        uBuf.rewind()
                        vBuf.rewind()
                        val uRem = uBuf.remaining()
                        val vRem = vBuf.remaining()
                        if (reusableUBuffer.size < uRem) reusableUBuffer = ByteArray(uRem)
                        if (reusableVBuffer.size < vRem) reusableVBuffer = ByteArray(vRem)
                        uBuf.get(reusableUBuffer, 0, uRem)
                        vBuf.get(reusableVBuffer, 0, vRem)
                        uPlaneData = reusableUBuffer
                        vPlaneData = reusableVBuffer
                        uvRowStride = uPlane.rowStride
                        uvPixelStride = uPlane.pixelStride
                    }
                }

                val dtMs = if (lastAnalyzeTimestampMs == 0L) 33L else (nowMs - lastAnalyzeTimestampMs).coerceIn(8L, 120L)
                lastAnalyzeTimestampMs = nowMs

                val t0 = SystemClock.elapsedRealtimeNanos()
                val motionEst = motionEstimator.estimateMotion(
                    y = reusableYBuffer,
                    width = w,
                    height = h,
                    rowStride = plane.rowStride,
                    pixelStride = plane.pixelStride
                )
                val hint = if (lastTrackingState == TrackingState.LOCKED || lastTrackingState == TrackingState.HOLDING) {
                    trackedHintQuad
                } else {
                    null
                }
                val result = liveDetector.detect(
                    y = reusableYBuffer,
                    width = w,
                    height = h,
                    rowStride = plane.rowStride,
                    pixelStride = plane.pixelStride,
                    previousQuad = hint,
                    u = uPlaneData,
                    v = vPlaneData,
                    uvRowStride = uvRowStride,
                    uvPixelStride = uvPixelStride
                )
                val stabilized = stabilizer.updateDetailed(
                    current = result?.quad,
                    motionScore = motionEst.score,
                    antiShakeMode = framePinMode,
                    shiftX = motionEst.dx,
                    shiftY = motionEst.dy,
                    frameIntervalMs = dtMs
                )
                val elapsedMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f

                lastTrackingState = stabilized.state
                if ((stabilized.state == TrackingState.LOCKED || stabilized.state == TrackingState.HOLDING) &&
                    stabilized.stabilizedQuad != null
                ) {
                    trackedHintQuad = stabilized.stabilizedQuad
                    val frameSnap = PinnedFrame(stabilized.stabilizedQuad, w, h, rotation, cropCopy, isMirrored)
                    latestStabilizedFrame = frameSnap
                    if (stabilized.state == TrackingState.LOCKED && framePinMode && pinnedFrame == null) {
                        pinnedFrame = frameSnap
                    }
                } else if (stabilized.state == TrackingState.SEARCHING) {
                    trackedHintQuad = null
                    latestStabilizedFrame = null
                }
                avgDetectMs = if (avgDetectMs <= 0f) elapsedMs else (avgDetectMs * 0.85f + elapsedMs * 0.15f)

                val showRaw = diagEnabled
                val justPinned = framePinMode && pinnedFrame != null

                runOnUiThread {
                    if (isFinishing || isDestroyed || uiMode != UiMode.CAMERA || isCapturing) return@runOnUiThread
                    overlay.update(
                        q = stabilized.stabilizedQuad,
                        sourceWidth = w,
                        sourceHeight = h,
                        rotation = rotation,
                        cropRect = cropCopy,
                        isMirrored = isMirrored,
                        trackingState = stabilized.state,
                        rawQuad = if (showRaw) stabilized.rawQuad else null,
                        scaleMode = PreviewScaleMode.FILL_CENTER,
                        isPinned = justPinned
                    )
                    shutterBtn.isLocked = stabilized.state == TrackingState.LOCKED
                    shutterBtn.autoProgress = if (autoCaptureEnabled && !justPinned && stabilized.state == TrackingState.LOCKED) {
                        stabilized.stabilityScore
                    } else {
                        0f
                    }
                    val pct = ((stabilized.stabilizedQuad?.confidence ?: 0f) * 100f).toInt()
                    statusPill.text = when {
                        justPinned -> getString(R.string.status_pin_locked)
                        framePinMode -> getString(R.string.status_pin_waiting)
                        cameraPurpose == CameraPurpose.ID_CARD_FRONT && stabilized.state != TrackingState.LOCKED ->
                            getString(R.string.idcard_camera_front_hint)
                        cameraPurpose == CameraPurpose.ID_CARD_BACK && stabilized.state != TrackingState.LOCKED ->
                            getString(R.string.idcard_camera_back_hint)
                        cameraPurpose == CameraPurpose.ID_CARD_FRONT ->
                            "${getString(R.string.idcard_camera_front_pill)} · $pct%"
                        cameraPurpose == CameraPurpose.ID_CARD_BACK ->
                            "${getString(R.string.idcard_camera_back_pill)} · $pct%"
                        stabilized.state == TrackingState.SEARCHING -> getString(R.string.status_searching)
                        stabilized.state == TrackingState.ACQUIRING -> getString(R.string.status_acquiring)
                        stabilized.state == TrackingState.HOLDING -> getString(R.string.status_holding, pct)
                        else -> getString(
                            if (autoCaptureEnabled) R.string.status_locked_steady else R.string.status_locked_manual,
                            pct
                        )
                    }
                    if (showRaw) {
                        val s = stabilized.stabilizedQuad?.sideScores
                        diagPanel.text = buildString {
                            append("${stabilized.state} ${w}x$h rot=$rotation steady=${fmt(stabilized.stabilityScore)}\n")
                            append("detect=${String.format(Locale.US, "%.1f", avgDetectMs)}ms fps=${String.format(Locale.US, "%.1f", analysisFps)} motion=${fmt(motionEst.score)}\n")
                            if (s != null) append("sides[T=${fmt(s.top)} R=${fmt(s.right)} B=${fmt(s.bottom)} L=${fmt(s.left)}]")
                        }
                    }
                    if (autoCaptureEnabled && !framePinMode && stabilized.state == TrackingState.LOCKED && stabilized.stabilityScore >= 1.0f) {
                        captureDocument()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Frame analysis failed", t)
            } finally {
                image.close()
                analyzing.set(false)
            }
        }

        try {
            provider.unbindAll()
            val viewPort = previewView.viewPort
            activeCamera = if (viewPort != null) {
                val useCaseGroup = UseCaseGroup.Builder()
                    .addUseCase(preview)
                    .addUseCase(capture)
                    .addUseCase(analysis)
                    .setViewPort(viewPort)
                    .build()
                provider.bindToLifecycle(this, cameraSelector, useCaseGroup)
            } else {
                provider.bindToLifecycle(this, cameraSelector, preview, capture, analysis)
            }
            val hasFlash = activeCamera?.cameraInfo?.hasFlashUnit() == true
            flashToggle.isEnabled = hasFlash
            flashToggle.alpha = if (hasFlash) 1f else 0.45f
            boundViewWidth = previewView.width
            boundViewHeight = previewView.height
        } catch (e: Exception) {
            statusPill.text = getString(R.string.status_camera_error, e.message ?: "unknown")
        }
    }

    private fun fmt(v: Float): String = String.format(Locale.US, "%.2f", v)

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(commitUndoRunnable)
        pendingUndoDelete.clear()
        pdfReader.closeDocument()
        editingRawBitmap?.recycle(); editingRawBitmap = null
        BatchSessionRepository.clearSession(this)
        IdCardSessionRepository.clear(this)
        executor.shutdown()
    }

    private fun prepareNamedPdfShareUri(sourceFile: File, rawName: String): Uri? {
        val cleanName = rawName
            .substringAfterLast('/')
            .trim()
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .ifBlank { "Pdf_DNScanner.pdf" }
            .let { if (it.endsWith(".pdf", ignoreCase = true)) it else "$it.pdf" }
        return runCatching {
            val sharedDir = File(cacheDir, "shared").apply { mkdirs() }
            val namedFile = File(sharedDir, cleanName)
            sourceFile.copyTo(namedFile, overwrite = true)
            ScanImageHelper.preparePdfShareUri(this, namedFile)
        }.getOrNull()
    }

    private fun launchPdfShareChooser(uri: Uri, fileName: String) {
        val cleanName = if (fileName.endsWith(".pdf", ignoreCase = true)) fileName else "$fileName.pdf"
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, cleanName)
            putExtra(Intent.EXTRA_SUBJECT, cleanName.substringBeforeLast('.'))
            clipData = ClipData.newRawUri(cleanName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(share, getString(R.string.action_share)))
    }

    companion object {
        private const val TAG = "DNScannerMain"
    }
}
