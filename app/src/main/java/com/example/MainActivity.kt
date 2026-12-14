package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.docscan.engine.DocumentDetector
import com.example.docscan.engine.LiveQuadStabilizer
import com.example.docscan.engine.MotionEstimator
import com.example.docscan.engine.TrackingState
import com.example.docscan.model.PreviewScaleMode
import com.example.docscan.ui.QuadOverlayView
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private val executor = Executors.newSingleThreadExecutor()
    private val detector = DocumentDetector()
    private val stabilizer = LiveQuadStabilizer()
    private val motionEstimator = MotionEstimator()
    private val analyzing = AtomicBoolean(false)

    // Analyzer-thread-owned state (zero per-frame heap churn)
    private var reusableYBuffer = ByteArray(0)
    private var lastAnalyzedAtMs = 0L
    private var lastTrackingState = TrackingState.SEARCHING
    private var lastMotionScore = 0f
    private var avgDetectMs = 0f
    private var analysisFps = 0f
    private var lastFpsWindowMs = 0L
    private var framesInWindow = 0

    @Volatile
    private var diagEnabled = false

    @Volatile
    private var photoTestMode = false

    private lateinit var previewView: PreviewView
    private lateinit var testPhotoView: ImageView
    private lateinit var overlay: QuadOverlayView
    private lateinit var status: TextView
    private lateinit var diagToggle: TextView
    private lateinit var photoTestBtn: TextView
    private lateinit var diagPanel: TextView

    private var currentTestBitmap: Bitmap? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var boundViewWidth = 0
    private var boundViewHeight = 0

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            startCamera()
        } else {
            status.text = getString(R.string.status_camera_permission_needed)
        }
    }

    private val pickPhoto = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            runPhotoEvaluation(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val density = resources.displayMetrics.density
        val minTouchPx = (48 * density).toInt()
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            contentDescription = getString(R.string.desc_camera_preview)
        }
        testPhotoView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            contentDescription = getString(R.string.desc_test_photo_view)
        }
        overlay = QuadOverlayView(this).apply {
            contentDescription = getString(R.string.desc_quad_overlay)
        }

        fun pillBackground(bgColor: Int) = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = 20f * density
        }

        status = TextView(this).apply {
            text = getString(R.string.status_prompt_paper)
            textSize = 14f
            setTextColor(Color.WHITE)
            background = pillBackground(0xB30D1F1A.toInt())
            val padH = (14 * density).toInt()
            val padV = (8 * density).toInt()
            setPadding(padH, padV, padH, padV)
        }

        diagToggle = TextView(this).apply {
            text = getString(R.string.action_diag)
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            minHeight = minTouchPx
            minWidth = minTouchPx
            background = pillBackground(0x991C2B25.toInt())
            val padH = (12 * density).toInt()
            setPadding(padH, 0, padH, 0)
            setOnClickListener {
                diagEnabled = !diagEnabled
                background = pillBackground(if (diagEnabled) 0xCC19B77A.toInt() else 0x991C2B25.toInt())
                diagPanel.visibility = if (diagEnabled) View.VISIBLE else View.GONE
            }
        }

        photoTestBtn = TextView(this).apply {
            text = getString(R.string.action_test_photo)
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            minHeight = minTouchPx
            minWidth = minTouchPx
            background = pillBackground(0x991C2B25.toInt())
            val padH = (12 * density).toInt()
            setPadding(padH, 0, padH, 0)
            setOnClickListener {
                if (photoTestMode) {
                    exitPhotoTestMode()
                } else {
                    pickPhoto.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                }
            }
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val gap = (8 * density).toInt()
            addView(
                status,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = gap
                }
            )
            addView(
                diagToggle,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = gap
                }
            )
            addView(
                photoTestBtn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        diagPanel = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFE6FFF4.toInt())
            background = GradientDrawable().apply {
                setColor(0xCC091410.toInt())
                cornerRadius = 12f * density
            }
            val pad = (12 * density).toInt()
            setPadding(pad, pad, pad, pad)
            visibility = View.GONE
        }

        root.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        root.addView(testPhotoView, FrameLayout.LayoutParams(-1, -1))
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        root.addView(
            topBar,
            FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply {
                marginStart = (12 * density).toInt()
                marginEnd = (12 * density).toInt()
            }
        )
        root.addView(
            diagPanel,
            FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                val m = (12 * density).toInt()
                marginStart = m
                marginEnd = m
            }
        )

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            (topBar.layoutParams as FrameLayout.LayoutParams).topMargin = bars.top + (10 * density).toInt()
            (diagPanel.layoutParams as FrameLayout.LayoutParams).bottomMargin = bars.bottom + (14 * density).toInt()
            topBar.requestLayout()
            diagPanel.requestLayout()
            insets
        }

        previewView.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val vw = right - left
            val vh = bottom - top
            if (!photoTestMode && vw > 0 && vh > 0 && (vw != boundViewWidth || vh != boundViewHeight)) {
                cameraProvider?.let { provider ->
                    previewView.post {
                        if (!isFinishing && !isDestroyed && !photoTestMode) {
                            bindCameraUseCases(provider)
                        }
                    }
                }
            }
        }

        setContentView(root)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            permission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun runPhotoEvaluation(uri: Uri) {
        photoTestMode = true
        photoTestBtn.text = getString(R.string.action_back_camera)
        previewView.visibility = View.INVISIBLE
        testPhotoView.visibility = View.VISIBLE

        executor.execute {
            try {
                val decoded = contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream)
                } ?: return@execute
                val maxDim = 960
                val scale = minOf(1f, maxDim.toFloat() / max(decoded.width, decoded.height))
                val bw = max(32, (decoded.width * scale).roundToInt())
                val bh = max(32, (decoded.height * scale).roundToInt())
                val bmp = if (scale < 1f) Bitmap.createScaledBitmap(decoded, bw, bh, true) else decoded
                if (bmp !== decoded) decoded.recycle()

                val pixels = IntArray(bw * bh)
                bmp.getPixels(pixels, 0, bw, 0, 0, bw, bh)
                val yPlane = ByteArray(bw * bh)
                for (i in pixels.indices) {
                    val p = pixels[i]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    yPlane[i] = ((77 * r + 150 * g + 29 * b) shr 8).coerceIn(0, 255).toByte()
                }

                val t0 = SystemClock.elapsedRealtimeNanos()
                val result = detector.detect(yPlane, bw, bh, rowStride = bw, pixelStride = 1)
                val ms = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f

                runOnUiThread {
                    if (isFinishing || isDestroyed || !photoTestMode) {
                        bmp.recycle()
                        return@runOnUiThread
                    }
                    currentTestBitmap?.recycle()
                    currentTestBitmap = bmp
                    testPhotoView.setImageBitmap(bmp)
                    overlay.update(
                        q = result?.quad,
                        sourceWidth = bw,
                        sourceHeight = bh,
                        rotation = 0,
                        cropRect = Rect(0, 0, bw, bh),
                        isMirrored = false,
                        trackingState = if (result != null) TrackingState.LOCKED else TrackingState.SEARCHING,
                        scaleMode = PreviewScaleMode.FIT_CENTER
                    )
                    status.text = if (result != null) {
                        getString(R.string.status_photo_detected, (result.quality * 100f).toInt(), ms.roundToInt())
                    } else {
                        getString(R.string.status_photo_missed, ms.roundToInt())
                    }
                    if (diagEnabled) {
                        val s = result?.quad?.sideScores
                        diagPanel.text = buildString {
                            append("PHOTO TEST  ${bw}x$bh  detect=${String.format(Locale.US, "%.2f", ms)}ms\n")
                            if (result != null && s != null) {
                                append(
                                    "conf=${String.format(Locale.US, "%.2f", result.quality)}  " +
                                        "sides[T=${fmt(s.top)} R=${fmt(s.right)} B=${fmt(s.bottom)} L=${fmt(s.left)}]"
                                )
                            } else {
                                append("No valid quad above confidence threshold")
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Photo evaluation failed", t)
            }
        }
    }

    private fun exitPhotoTestMode() {
        photoTestMode = false
        photoTestBtn.text = getString(R.string.action_test_photo)
        testPhotoView.setImageDrawable(null)
        currentTestBitmap?.recycle()
        currentTestBitmap = null
        testPhotoView.visibility = View.GONE
        previewView.visibility = View.VISIBLE
        stabilizer.reset()
        motionEstimator.reset()
        overlay.update(null, 0, 0)
        status.text = getString(R.string.status_searching)
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (isFinishing || isDestroyed) return@addListener
            try {
                val provider = future.get()
                cameraProvider = provider
                previewView.post {
                    if (!isFinishing && !isDestroyed) {
                        bindCameraUseCases(provider)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "CameraProvider initialization failed", e)
                status.text = getString(R.string.status_camera_error, e.message ?: "unknown")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCameraUseCases(provider: ProcessCameraProvider) {
        val preview = Preview.Builder().build().also {
            it.surfaceProvider = previewView.surfaceProvider
        }

        val resolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(640, 480),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setResolutionSelector(resolutionSelector)
            .build()

        val hasBack = runCatching { provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) }.getOrDefault(false)
        val cameraSelector = if (hasBack) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        val isMirrored = !hasBack
        analysis.setAnalyzer(executor) { image ->
            if (photoTestMode || !analyzing.compareAndSet(false, true)) {
                image.close()
                return@setAnalyzer
            }
            try {
                val nowMs = SystemClock.elapsedRealtime()
                val minIntervalMs = if (lastTrackingState == TrackingState.LOCKED && lastMotionScore < 0.20f) {
                    38L
                } else {
                    22L
                }
                if (nowMs - lastAnalyzedAtMs < minIntervalMs) {
                    return@setAnalyzer
                }
                lastAnalyzedAtMs = nowMs

                framesInWindow++
                if (lastFpsWindowMs == 0L) {
                    lastFpsWindowMs = nowMs
                } else if (nowMs - lastFpsWindowMs >= 1000L) {
                    analysisFps = framesInWindow * 1000f / (nowMs - lastFpsWindowMs)
                    framesInWindow = 0
                    lastFpsWindowMs = nowMs
                }

                val plane = image.planes[0]
                val buffer = plane.buffer
                buffer.rewind()
                val remaining = buffer.remaining()
                if (reusableYBuffer.size < remaining) {
                    reusableYBuffer = ByteArray(remaining)
                }
                buffer.get(reusableYBuffer, 0, remaining)

                val t0 = SystemClock.elapsedRealtimeNanos()
                val motionScore = motionEstimator.computeMotionDiff(
                    y = reusableYBuffer,
                    width = image.width,
                    height = image.height,
                    rowStride = plane.rowStride,
                    pixelStride = plane.pixelStride
                )
                val result = detector.detect(
                    y = reusableYBuffer,
                    width = image.width,
                    height = image.height,
                    rowStride = plane.rowStride,
                    pixelStride = plane.pixelStride
                )
                val stabilized = stabilizer.updateDetailed(result?.quad, motionScore)
                val elapsedMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f

                lastTrackingState = stabilized.state
                lastMotionScore = motionScore
                avgDetectMs = if (avgDetectMs <= 0f) elapsedMs else (avgDetectMs * 0.85f + elapsedMs * 0.15f)

                val w = image.width
                val h = image.height
                val cropCopy = Rect(image.cropRect)
                val rotation = image.imageInfo.rotationDegrees
                val displayMs = avgDetectMs.roundToInt().coerceAtLeast(1)
                val showRaw = diagEnabled

                runOnUiThread {
                    if (isFinishing || isDestroyed || photoTestMode) return@runOnUiThread
                    overlay.update(
                        q = stabilized.stabilizedQuad,
                        sourceWidth = w,
                        sourceHeight = h,
                        rotation = rotation,
                        cropRect = cropCopy,
                        isMirrored = isMirrored,
                        trackingState = stabilized.state,
                        rawQuad = if (showRaw) stabilized.rawQuad else null,
                        scaleMode = PreviewScaleMode.FILL_CENTER
                    )
                    status.text = when (stabilized.state) {
                        TrackingState.SEARCHING -> getString(R.string.status_searching)
                        TrackingState.ACQUIRING -> getString(R.string.status_acquiring)
                        TrackingState.HOLDING -> {
                            val pct = ((stabilized.stabilizedQuad?.confidence ?: 0f) * 100f).toInt()
                            getString(R.string.status_holding, pct)
                        }
                        TrackingState.LOCKED -> {
                            val pct = ((stabilized.stabilizedQuad?.confidence ?: 0f) * 100f).toInt()
                            getString(R.string.status_detected, pct, displayMs)
                        }
                    }
                    if (showRaw) {
                        val s = stabilized.stabilizedQuad?.sideScores
                        diagPanel.text = buildString {
                            append(
                                "${stabilized.state}  ${w}x$h rot=$rotation  " +
                                    "crop=(${cropCopy.left},${cropCopy.top},${cropCopy.width()}x${cropCopy.height()})\n"
                            )
                            append(
                                "detect=${String.format(Locale.US, "%.1f", avgDetectMs)}ms  " +
                                    "fps=${String.format(Locale.US, "%.1f", analysisFps)}  " +
                                    "motion=${String.format(Locale.US, "%.2f", motionScore)}\n"
                            )
                            if (s != null) {
                                append("sides[T=${fmt(s.top)} R=${fmt(s.right)} B=${fmt(s.bottom)} L=${fmt(s.left)}]  (amber=raw, green=stab)")
                            } else {
                                append("sides[none]  (amber=raw, green=stab)")
                            }
                        }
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
            if (viewPort != null) {
                val useCaseGroup = UseCaseGroup.Builder()
                    .addUseCase(preview)
                    .addUseCase(analysis)
                    .setViewPort(viewPort)
                    .build()
                provider.bindToLifecycle(this, cameraSelector, useCaseGroup)
            } else {
                provider.bindToLifecycle(this, cameraSelector, preview, analysis)
            }
            boundViewWidth = previewView.width
            boundViewHeight = previewView.height
        } catch (e: Exception) {
            status.text = getString(R.string.status_camera_error, e.message ?: "unknown")
        }
    }

    private fun fmt(v: Float): String = String.format(Locale.US, "%.2f", v)

    override fun onDestroy() {
        super.onDestroy()
        currentTestBitmap?.recycle()
        currentTestBitmap = null
        executor.shutdown()
    }

    companion object {
        private const val TAG = "DocScanMain"
    }
}
