package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.docscan.engine.DocumentDetector
import com.example.docscan.engine.LiveQuadStabilizer
import com.example.docscan.engine.MotionEstimator
import com.example.docscan.engine.PerspectiveWarper
import com.example.docscan.engine.RecentPdfItem
import com.example.docscan.engine.RecentPdfRepository
import com.example.docscan.engine.ScanFilterMode
import com.example.docscan.engine.ScanImageHelper
import com.example.docscan.engine.TrackingState
import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.PreviewScaleMode
import com.example.docscan.ui.CropAdjustView
import com.example.docscan.ui.HomeDashboardScreen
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

    private enum class UiMode { HOME, CAMERA, CROP_ADJUST, RESULT, PDF_READER }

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

    private var capturedSourceBitmap: Bitmap? = null
    private var dewarpedOriginalBitmap: Bitmap? = null
    private var displayedResultBitmap: Bitmap? = null
    private val scannedPagesQueue = ArrayList<Bitmap>()
    private var currentFilter = ScanFilterMode.ENHANCED

    private val recentPdfsState = mutableStateOf<List<RecentPdfItem>>(emptyList())
    private var pendingDownloadSourceFile: File? = null

    // Home & Camera UI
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

    // Crop & Result & PDF UI
    private lateinit var cropContainer: FrameLayout
    private lateinit var cropAdjustView: CropAdjustView
    private lateinit var resultContainer: FrameLayout
    private lateinit var resultImageView: ImageView
    private lateinit var filterOriginalBtn: TextView
    private lateinit var filterEnhancedBtn: TextView
    private lateinit var filterBwBtn: TextView
    private lateinit var resultA4Btn: TextView
    private lateinit var pdfReader: PdfReaderController

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            ensureCameraStarted()
        } else {
            statusPill.text = getString(R.string.status_camera_permission_needed)
            Toast.makeText(this, R.string.status_camera_permission_needed, Toast.LENGTH_SHORT).show()
        }
    }

    private val pickPhoto = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) openImportedPhoto(uri)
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
                        pdfReader.openFile(File(imported.filePath)) { ok ->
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
        pendingDownloadSourceFile = null
        if (uri != null && srcFile != null && srcFile.exists()) {
            executor.execute {
                val ok = runCatching {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        srcFile.inputStream().use { input -> input.copyTo(out) }
                    }
                    true
                }.getOrDefault(false)
                runOnUiThread {
                    Toast.makeText(
                        this,
                        getString(if (ok) R.string.status_pdf_saved_ok else R.string.status_pdf_saved_fail),
                        Toast.LENGTH_SHORT
                    ).show()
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
        buildResultUi(root, density)
        pdfReader = PdfReaderController(
            activity = this,
            executor = executor,
            onClose = { switchToHome() },
            onRequestSavePdf = { suggested -> savePdfLauncher.launch(suggested) }
        )
        root.addView(pdfReader.rootView, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
        switchToHome()
        refreshRecentPdfs()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when (uiMode) {
                    UiMode.PDF_READER -> {
                        pdfReader.closeDocument()
                        switchToHome()
                    }
                    UiMode.RESULT -> switchMode(UiMode.CROP_ADJUST)
                    UiMode.CROP_ADJUST -> returnToCamera()
                    UiMode.CAMERA -> switchToHome()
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
                    onStartAiScan = {
                        autoCaptureEnabled = true
                        autoA4Enabled = true
                        syncCameraModeToggles(density)
                        openCameraMode()
                    },
                    onOpenPdfPicker = {
                        openPdfLauncher.launch(arrayOf("application/pdf"))
                    },
                    onPickPhotoToPdf = {
                        autoA4Enabled = true
                        syncA4ToggleUi(density)
                        pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    onStartCameraA4 = {
                        autoCaptureEnabled = false
                        autoA4Enabled = true
                        syncCameraModeToggles(density)
                        openCameraMode()
                    },
                    onOpenRecentPdf = { item ->
                        val f = File(item.filePath)
                        if (f.exists()) {
                            pdfReader.openFile(f) { ok ->
                                if (ok) switchMode(UiMode.PDF_READER)
                            }
                        } else {
                            refreshRecentPdfs()
                        }
                    },
                    onShareRecentPdf = { item ->
                        val f = File(item.filePath)
                        val uri = ScanImageHelper.preparePdfShareUri(this@MainActivity, f)
                        if (uri != null) {
                            val share = Intent(Intent.ACTION_SEND).apply {
                                type = "application/pdf"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            startActivity(Intent.createChooser(share, getString(R.string.action_share)))
                        }
                    },
                    onDownloadRecentPdf = { item ->
                        pendingDownloadSourceFile = File(item.filePath)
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
            background = ScannerUiFactory.pillDrawable(0xB80D1F1A.toInt(), 20f, density)
            setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
        }

        autoToggle = ScannerUiFactory.makeActionPill(this, getString(R.string.action_auto_on), density, 0xCC19B77A.toInt()).apply {
            setOnClickListener {
                autoCaptureEnabled = !autoCaptureEnabled
                text = getString(if (autoCaptureEnabled) R.string.action_auto_on else R.string.action_auto_off)
                background = ScannerUiFactory.pillDrawable(if (autoCaptureEnabled) 0xCC19B77A.toInt() else 0xAA162620.toInt(), 22f, density)
                if (!autoCaptureEnabled) shutterBtn.autoProgress = 0f
            }
        }

        a4Toggle = ScannerUiFactory.makeActionPill(this, getString(R.string.action_a4_on), density, 0xCC19B77A.toInt()).apply {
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
                background = ScannerUiFactory.pillDrawable(if (torchEnabled) 0xCCFFB300.toInt() else 0xAA162620.toInt(), 22f, density)
            }
        }

        diagToggle = ScannerUiFactory.makeActionPill(this, getString(R.string.action_diag), density).apply {
            setOnClickListener {
                diagEnabled = !diagEnabled
                background = ScannerUiFactory.pillDrawable(if (diagEnabled) 0xCC19B77A.toInt() else 0xAA162620.toInt(), 22f, density)
                diagPanel.visibility = if (diagEnabled) View.VISIBLE else View.GONE
            }
        }

        homeBackBtn = ScannerUiFactory.makeActionPill(this, "‹ ${getString(R.string.home_back_home)}", density).apply {
            setOnClickListener { switchToHome() }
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
            setTextColor(0xFFE6FFF4.toInt())
            background = ScannerUiFactory.pillDrawable(0xCC091410.toInt(), 12f, density)
            val pad = (10 * density).toInt()
            setPadding(pad, pad, pad, pad)
            visibility = View.GONE
        }

        pickPhotoBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.action_test_photo), density).apply {
            setOnClickListener {
                pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        }

        openPdfBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.action_open_pdf), density, 0xCC1D3B31.toInt()).apply {
            setOnClickListener {
                openPdfLauncher.launch(arrayOf("application/pdf"))
            }
        }

        val shutterSize = (76 * density).toInt()
        shutterBtn = ShutterButton(this).apply {
            contentDescription = getString(R.string.desc_shutter_button)
            setOnClickListener { captureDocument() }
        }

        savedBadgeBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.scans_count_badge, 0), density, 0xCC19B77A.toInt()).apply {
            isEnabled = false
            alpha = 0.45f
            setOnClickListener { openQueueAsPdf() }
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
            background = ScannerUiFactory.pillDrawable(0xB3091410.toInt(), 28f, density)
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
        cropContainer = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        cropAdjustView = CropAdjustView(this).apply {
            contentDescription = getString(R.string.desc_crop_adjust)
        }
        val hintLabel = TextView(this).apply {
            text = getString(R.string.crop_hint)
            textSize = 13.5f
            setTextColor(Color.WHITE)
            background = ScannerUiFactory.pillDrawable(0xB30D1F1A.toInt(), 20f, density)
            setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
        }
        val retakeBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.action_retake), density).apply {
            setOnClickListener { returnToCamera() }
        }
        val applyBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.action_crop_apply), density, 0xFF19B77A.toInt()).apply {
            setOnClickListener { applyPerspectiveWarp() }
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

    private fun buildResultUi(root: FrameLayout, density: Float) {
        resultContainer = FrameLayout(this).apply { setBackgroundColor(0xFF0A110E.toInt()) }
        resultImageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = getString(R.string.desc_result_preview)
        }

        filterOriginalBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.filter_original), density).apply {
            setOnClickListener { applyResultFilter(ScanFilterMode.ORIGINAL, density) }
        }
        filterEnhancedBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.filter_enhanced), density, 0xFF19B77A.toInt()).apply {
            setOnClickListener { applyResultFilter(ScanFilterMode.ENHANCED, density) }
        }
        filterBwBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.filter_bw), density).apply {
            setOnClickListener { applyResultFilter(ScanFilterMode.BLACK_WHITE, density) }
        }
        resultA4Btn = ScannerUiFactory.makeActionPill(this, getString(R.string.action_a4_on), density, 0xCC19B77A.toInt()).apply {
            setOnClickListener {
                autoA4Enabled = !autoA4Enabled
                syncA4ToggleUi(density)
                applyPerspectiveWarp()
            }
        }
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val gap = (8 * density).toInt()
            addView(filterOriginalBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(filterEnhancedBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(filterBwBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(resultA4Btn, LinearLayout.LayoutParams(-2, -2))
        }

        val adjustBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.action_adjust_corners), density).apply {
            setOnClickListener { switchMode(UiMode.CROP_ADJUST) }
        }
        val addPageBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.action_add_page), density, 0xCC1D3B31.toInt()).apply {
            setOnClickListener { addCurrentPageAndScanNext() }
        }
        val exportPdfBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.action_export_pdf), density, 0xFF19B77A.toInt()).apply {
            setOnClickListener { exportCurrentToPdfReader() }
        }
        val saveBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.action_save), density).apply {
            setOnClickListener { saveCurrentResult() }
        }
        val shareBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.action_share), density).apply {
            setOnClickListener { shareCurrentResult() }
        }
        val nextBtn = ScannerUiFactory.makeActionPill(this, getString(R.string.action_scan_next), density).apply {
            setOnClickListener { returnToCamera() }
        }
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val gap = (8 * density).toInt()
            addView(exportPdfBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(addPageBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(saveBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(shareBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(adjustBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap })
            addView(nextBtn, LinearLayout.LayoutParams(-2, -2))
        }
        val actionsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(actionsRow)
        }

        val controlsColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(filterRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (10 * density).toInt() })
            addView(actionsScroll, LinearLayout.LayoutParams(-1, -2))
        }

        resultContainer.addView(resultImageView, FrameLayout.LayoutParams(-1, -1).apply {
            topMargin = (56 * density).toInt()
            bottomMargin = (140 * density).toInt()
        })
        resultContainer.addView(controlsColumn, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            marginStart = (12 * density).toInt()
            marginEnd = (12 * density).toInt()
        })

        ViewCompat.setOnApplyWindowInsetsListener(resultContainer) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            (resultImageView.layoutParams as FrameLayout.LayoutParams).topMargin = bars.top + (16 * density).toInt()
            (controlsColumn.layoutParams as FrameLayout.LayoutParams).bottomMargin = bars.bottom + (14 * density).toInt()
            resultImageView.requestLayout()
            controlsColumn.requestLayout()
            insets
        }
        root.addView(resultContainer, FrameLayout.LayoutParams(-1, -1))
    }

    private fun switchMode(mode: UiMode) {
        uiMode = mode
        homeComposeView.visibility = if (mode == UiMode.HOME) View.VISIBLE else View.GONE
        cameraContainer.visibility = if (mode == UiMode.CAMERA) View.VISIBLE else View.GONE
        cropContainer.visibility = if (mode == UiMode.CROP_ADJUST) View.VISIBLE else View.GONE
        resultContainer.visibility = if (mode == UiMode.RESULT) View.VISIBLE else View.GONE
        pdfReader.rootView.visibility = if (mode == UiMode.PDF_READER) View.VISIBLE else View.GONE
    }

    private fun refreshRecentPdfs() {
        executor.execute {
            val list = RecentPdfRepository.loadAll(this)
            runOnUiThread { recentPdfsState.value = list }
        }
    }

    private fun openCameraMode() {
        resetScannerTransientState()
        updateQueueBadge()
        switchMode(UiMode.CAMERA)
        statusPill.text = getString(
            if (framePinMode) R.string.status_pin_waiting else R.string.status_searching
        )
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

    private fun switchToHome() {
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
        resultImageView.setImageDrawable(null)
        capturedSourceBitmap?.recycle(); capturedSourceBitmap = null
        dewarpedOriginalBitmap?.recycle(); dewarpedOriginalBitmap = null
        displayedResultBitmap?.recycle(); displayedResultBitmap = null
        switchMode(UiMode.HOME)
        refreshRecentPdfs()
    }

    private fun syncCameraModeToggles(density: Float) {
        autoToggle.text = getString(if (autoCaptureEnabled) R.string.action_auto_on else R.string.action_auto_off)
        autoToggle.background = ScannerUiFactory.pillDrawable(
            if (autoCaptureEnabled) 0xCC19B77A.toInt() else 0xAA162620.toInt(),
            22f,
            density
        )
        if (!autoCaptureEnabled) shutterBtn.autoProgress = 0f
        syncA4ToggleUi(density)
    }

    private fun syncA4ToggleUi(density: Float) {
        val label = getString(if (autoA4Enabled) R.string.action_a4_on else R.string.action_a4_off)
        val bgColor = if (autoA4Enabled) 0xCC19B77A.toInt() else 0xAA162620.toInt()
        a4Toggle.text = label
        a4Toggle.background = ScannerUiFactory.pillDrawable(bgColor, 22f, density)
        resultA4Btn.text = label
        resultA4Btn.background = ScannerUiFactory.pillDrawable(bgColor, 22f, density)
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
            pinToggle.background = ScannerUiFactory.pillDrawable(0xAA162620.toInt(), 22f, density)
            statusPill.text = getString(R.string.status_searching)
        }
    }

    private fun updateQueueBadge() {
        val count = scannedPagesQueue.size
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
        resultImageView.setImageDrawable(null)
        capturedSourceBitmap?.recycle(); capturedSourceBitmap = null
        dewarpedOriginalBitmap?.recycle(); dewarpedOriginalBitmap = null
        displayedResultBitmap?.recycle(); displayedResultBitmap = null
    }

    private fun returnToCamera() {
        if (!cameraStarted) {
            switchToHome()
            return
        }
        resetScannerTransientState()
        updateQueueBadge()
        switchMode(UiMode.CAMERA)
        statusPill.text = getString(
            if (framePinMode) R.string.status_pin_waiting else R.string.status_searching
        )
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
        isCapturing = true
        statusPill.text = getString(R.string.status_capturing)

        capture.takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try {
                    val bmp = ScanImageHelper.imageProxyToBitmap(image, maxDim = 1440)
                    image.close()
                    if (bmp == null) {
                        onCaptureFailedUi()
                        return
                    }
                    val pin = if (framePinMode) pinnedFrame else null
                    val detected = if (pin != null) {
                        val spec = com.example.docscan.model.FrameMappingSpec(
                            frameWidth = pin.sourceWidth,
                            frameHeight = pin.sourceHeight,
                            crop = com.example.docscan.model.CropBounds(
                                pin.cropRect.left,
                                pin.cropRect.top,
                                pin.cropRect.right,
                                pin.cropRect.bottom
                            ),
                            rotationDegrees = pin.rotation,
                            viewWidth = bmp.width,
                            viewHeight = bmp.height,
                            isMirrored = pin.isMirrored,
                            scaleMode = PreviewScaleMode.FILL_CENTER
                        )
                        com.example.docscan.model.CoordinateMapper.mapQuad(pin.quad, spec)
                    } else {
                        val yuv = ScanImageHelper.bitmapToYuv420(bmp)
                        stillDetector.detect(
                            y = yuv.y,
                            width = yuv.width,
                            height = yuv.height,
                            rowStride = yuv.width,
                            u = yuv.u,
                            v = yuv.v,
                            uvRowStride = yuv.uvRowStride,
                            uvPixelStride = 1
                        )?.quad
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) {
                            bmp.recycle()
                            return@runOnUiThread
                        }
                        capturedSourceBitmap?.recycle()
                        capturedSourceBitmap = bmp
                        cropAdjustView.setImageAndQuad(bmp, detected)
                        isCapturing = false
                        switchMode(UiMode.CROP_ADJUST)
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

    private fun openImportedPhoto(uri: Uri) {
        isCapturing = true
        executor.execute {
            try {
                val bmp = ScanImageHelper.decodeUriScaled(this, uri, maxDim = 1440) ?: return@execute
                val yuv = ScanImageHelper.bitmapToYuv420(bmp)
                val detected = stillDetector.detect(
                    y = yuv.y,
                    width = yuv.width,
                    height = yuv.height,
                    rowStride = yuv.width,
                    u = yuv.u,
                    v = yuv.v,
                    uvRowStride = yuv.uvRowStride,
                    uvPixelStride = 1
                )?.quad
                runOnUiThread {
                    if (isFinishing || isDestroyed) {
                        bmp.recycle()
                        return@runOnUiThread
                    }
                    capturedSourceBitmap?.recycle()
                    capturedSourceBitmap = bmp
                    cropAdjustView.setImageAndQuad(bmp, detected)
                    isCapturing = false
                    switchMode(UiMode.CROP_ADJUST)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Import photo failed", t)
                runOnUiThread { isCapturing = false }
            }
        }
    }

    private fun applyPerspectiveWarp() {
        val src = capturedSourceBitmap ?: return
        val quad = cropAdjustView.currentQuad()
        val density = resources.displayMetrics.density
        val useA4 = autoA4Enabled
        executor.execute {
            val warped = PerspectiveWarper.warpQuad(src, quad, maxOutputSide = 1600, forceA4 = useA4)
            val filtered = PerspectiveWarper.applyFilter(warped, currentFilter)
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    warped.recycle()
                    if (filtered !== warped) filtered.recycle()
                    return@runOnUiThread
                }
                dewarpedOriginalBitmap?.recycle()
                dewarpedOriginalBitmap = warped
                if (displayedResultBitmap !== warped) displayedResultBitmap?.recycle()
                displayedResultBitmap = filtered
                resultImageView.setImageBitmap(filtered)
                updateFilterButtonColors(density)
                switchMode(UiMode.RESULT)
            }
        }
    }

    private fun addCurrentPageAndScanNext() {
        val bmp = displayedResultBitmap ?: return
        val copy = bmp.copy(Bitmap.Config.ARGB_8888, false)
        scannedPagesQueue.add(copy)
        Toast.makeText(this, getString(R.string.scans_count_badge, scannedPagesQueue.size), Toast.LENGTH_SHORT).show()
        returnToCamera()
    }

    private fun exportCurrentToPdfReader() {
        val current = displayedResultBitmap ?: return
        val pages = ArrayList<Bitmap>(scannedPagesQueue.size + 1).apply {
            addAll(scannedPagesQueue)
            add(current)
        }
        openBitmapsInPdfReader(pages)
    }

    private fun openQueueAsPdf() {
        if (scannedPagesQueue.isEmpty()) return
        openBitmapsInPdfReader(scannedPagesQueue.toList())
    }

    private fun openBitmapsInPdfReader(pages: List<Bitmap>) {
        val useA4 = autoA4Enabled
        executor.execute {
            val cacheFile = ScanImageHelper.saveScanPdfToCache(this, pages, a4Page = useA4)
            if (cacheFile == null) {
                runOnUiThread {
                    Toast.makeText(this, getString(R.string.status_pdf_saved_fail), Toast.LENGTH_SHORT).show()
                }
                return@execute
            }
            val savedItem = RecentPdfRepository.saveScannedPdf(this, cacheFile, isA4 = useA4, dpiLabel = "200 DPI")
            val updatedList = RecentPdfRepository.loadAll(this)
            val targetFile = savedItem?.let { File(it.filePath) } ?: cacheFile
            runOnUiThread {
                recentPdfsState.value = updatedList
                scannedPagesQueue.forEach { if (!it.isRecycled) it.recycle() }
                scannedPagesQueue.clear()
                updateQueueBadge()
                pdfReader.openFile(targetFile) { ok ->
                    if (ok) {
                        switchMode(UiMode.PDF_READER)
                    }
                }
            }
        }
    }

    private fun applyResultFilter(mode: ScanFilterMode, density: Float) {
        currentFilter = mode
        updateFilterButtonColors(density)
        val base = dewarpedOriginalBitmap ?: return
        executor.execute {
            val filtered = PerspectiveWarper.applyFilter(base, mode)
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    if (filtered !== base) filtered.recycle()
                    return@runOnUiThread
                }
                if (displayedResultBitmap !== base && displayedResultBitmap !== filtered) {
                    displayedResultBitmap?.recycle()
                }
                displayedResultBitmap = filtered
                resultImageView.setImageBitmap(filtered)
            }
        }
    }

    private fun updateFilterButtonColors(density: Float) {
        val active = 0xFF19B77A.toInt()
        val idle = 0xAA162620.toInt()
        filterOriginalBtn.background = ScannerUiFactory.pillDrawable(if (currentFilter == ScanFilterMode.ORIGINAL) active else idle, 22f, density)
        filterEnhancedBtn.background = ScannerUiFactory.pillDrawable(if (currentFilter == ScanFilterMode.ENHANCED) active else idle, 22f, density)
        filterBwBtn.background = ScannerUiFactory.pillDrawable(if (currentFilter == ScanFilterMode.BLACK_WHITE) active else idle, 22f, density)
    }

    private fun saveCurrentResult() {
        val bmp = displayedResultBitmap ?: return
        executor.execute {
            val ok = ScanImageHelper.saveScan(this, bmp)
            runOnUiThread {
                Toast.makeText(
                    this,
                    getString(if (ok) R.string.status_saved_ok else R.string.status_saved_fail),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun shareCurrentResult() {
        val bmp = displayedResultBitmap ?: return
        executor.execute {
            val uri = ScanImageHelper.prepareShareUri(this, bmp) ?: return@execute
            runOnUiThread {
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "image/jpeg"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(share, getString(R.string.action_share)))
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
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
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
                if (stabilized.state == TrackingState.LOCKED && stabilized.stabilizedQuad != null) {
                    trackedHintQuad = stabilized.stabilizedQuad
                    val frameSnap = PinnedFrame(stabilized.stabilizedQuad, w, h, rotation, cropCopy, isMirrored)
                    latestStabilizedFrame = frameSnap
                    if (framePinMode && pinnedFrame == null) {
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
        pdfReader.closeDocument()
        capturedSourceBitmap?.recycle(); capturedSourceBitmap = null
        dewarpedOriginalBitmap?.recycle(); dewarpedOriginalBitmap = null
        displayedResultBitmap?.recycle(); displayedResultBitmap = null
        scannedPagesQueue.forEach { if (!it.isRecycled) it.recycle() }
        scannedPagesQueue.clear()
        executor.shutdown()
    }

    companion object {
        private const val TAG = "DocScanMain"
    }
}
