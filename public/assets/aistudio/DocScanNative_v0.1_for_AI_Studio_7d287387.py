# -*- coding: utf-8 -*-
"""DOCSCAN NATIVE v0.1 — READABLE SOURCE BUNDLE FOR AI STUDIO

All Kotlin, XML, Gradle and README files are embedded below as readable text.
Upload this single .py file to an AI coding assistant to provide the project
source without requiring ZIP upload support.

Optional extraction on a computer with Python 3.10+:
    python DocScanNative_v0.1_for_AI_Studio.py
This recreates the DocScanNative/ folder beside this script. It does not build
an APK or install anything.
"""
from pathlib import Path

PROJECT_FILES = {
    'DocScanNative/README.md': r'''# DocScan Native — Android Kotlin starter

Bản nền đầu tiên tập trung vào CameraX, nhận diện tứ giác từ luma/Sobel và ổn định đường viền theo thời gian.

## Yêu cầu
- Android Studio Ladybug hoặc mới hơn
- JDK 17
- Android SDK 35
- Điện thoại Android API 26+

## Mở dự án
Mở thư mục `DocScanNative` trong Android Studio, chờ Gradle Sync, sau đó chạy app trên điện thoại thật và cấp quyền Camera.

## Kiến trúc hiện tại
- `MainActivity.kt`: CameraX Preview + ImageAnalysis, lấy plane Y và điều phối detector.
- `engine/DocumentDetector.kt`: bộ dò cạnh Sobel, morphology, connected components, convex hull, ước lượng bốn góc và chấm điểm cơ bản.
- `engine/LiveQuadStabilizer.kt`: làm mượt bốn góc và giữ kết quả ngắn hạn khi mất detection.
- `model/DocumentQuad.kt`: mô hình tứ giác, kiểm tra tính lồi và diện tích.
- `ui/QuadOverlayView.kt`: vẽ đường viền lên camera preview.

## Giới hạn quan trọng của bản 0.1
Đây là nền tảng chạy thử, chưa phải chất lượng CamScanner. Detector hiện dùng connected components trên ảnh cạnh rồi lấy bốn điểm cực trị của convex hull. Nó có thể nhầm nền có nhiều đường viền, chưa có RANSAC line fitting đầy đủ, border dissimilarity map, Sobel edge snapping tối ưu, motion signature, homography, auto capture hoặc xử lý phối cảnh. Overlay đã xoay tọa độ theo `imageInfo.rotationDegrees` và dùng phép scale kiểu FILL_CENTER. Vẫn cần đối chiếu cropRect và PreviewView transformation trên các thiết bị có tỷ lệ cảm biến/màn hình khác nhau trước khi phát hành.

## Lộ trình kỹ thuật kế tiếp
1. Hoàn thiện tọa độ: xoay theo `imageInfo.rotationDegrees`, xử lý cropRect và mapping chính xác sang PreviewView.
2. Thay extrema-only bằng RANSAC bốn cạnh + giao điểm đường thẳng; thêm scoring theo cạnh.
3. Bổ sung border dissimilarity, adaptive threshold/Otsu và tinh chỉnh cạnh Sobel.
4. Motion signature + adaptive stabilizer + trạng thái mất/khôi phục detection.
5. Bộ test ảnh chuẩn: A4 trên nền sáng/tối, nền hoa văn, bóng đổ, giấy cong, che khuất một phần.

## Liên hệ với APK tham chiếu
APK `ScanA4_DVT.apk` có metadata Kotlin trỏ tới `DocumentDetector.kt` và tên hàm như `fitQuadByRansacSides`, `snapQuadToSobelEdges`, `scoreQuadCandidate`, `detectByCenterRayCast`, `convexHull`, cùng các dấu vết `LiveQuadStabilizer`, `blendQuads`, `computeMotionDiff`. Dự án này là mã mới viết lại theo kiến trúc nghiên cứu, không chứa mã nguồn trích xuất của APK.
''',

    'DocScanNative/app/src/main/AndroidManifest.xml': r'''<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <uses-feature android:name="android.hardware.camera.any" android:required="true" />
    <uses-permission android:name="android.permission.CAMERA" />
    <application android:theme="@style/AppTheme" android:label="DocScan Native" android:allowBackup="false" android:supportsRtl="true">
        <activity android:name=".MainActivity" android:screenOrientation="portrait" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>
''',

    'DocScanNative/app/src/main/res/values/styles.xml': r'''<resources>
    <style name="AppTheme" parent="android:style/Theme.Material.Light.NoActionBar">
        <item name="android:fontFamily">sans</item>
        <item name="android:colorAccent">#19B77A</item>
        <item name="android:navigationBarColor">#000000</item>
        <item name="android:statusBarColor">#000000</item>
        <item name="android:windowLightStatusBar">false</item>
    </style>
</resources>
''',

    'DocScanNative/app/src/main/java/com/example/docscan/model/DocumentQuad.kt': r'''package com.example.docscan.model

import kotlin.math.abs
import kotlin.math.hypot

/** Corner order: top-left, top-right, bottom-right, bottom-left. */
data class PointF2(val x: Float, val y: Float)

data class DocumentQuad(
    val tl: PointF2,
    val tr: PointF2,
    val br: PointF2,
    val bl: PointF2,
    val confidence: Float = 0f
) {
    fun points() = listOf(tl, tr, br, bl)
    fun area(): Float {
        val p = points()
        var sum = 0f
        for (i in p.indices) {
            val a = p[i]; val b = p[(i + 1) % p.size]
            sum += a.x * b.y - b.x * a.y
        }
        return abs(sum) * 0.5f
    }
    fun isValid(width: Int, height: Int): Boolean {
        val a = area()
        if (a < width * height * 0.035f) return false
        val p = points()
        if (p.any { it.x !in 0f..width.toFloat() || it.y !in 0f..height.toFloat() }) return false
        // Convexity: all consecutive cross products must have the same sign.
        val crosses = p.indices.map { i ->
            val a0 = p[i]; val b = p[(i + 1) % 4]; val c = p[(i + 2) % 4]
            (b.x - a0.x) * (c.y - b.y) - (b.y - a0.y) * (c.x - b.x)
        }
        return crosses.all { it > 1f } || crosses.all { it < -1f }
    }
    fun maxCornerDistance(other: DocumentQuad): Float = points().zip(other.points()).maxOf { (a,b) -> hypot(a.x-b.x, a.y-b.y) }
}
''',

    'DocScanNative/app/src/main/java/com/example/docscan/ui/QuadOverlayView.kt': r'''package com.example.docscan.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.example.docscan.model.DocumentQuad

class QuadOverlayView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color=0xff20d68a.toInt(); style=Paint.Style.STROKE; strokeWidth=5f }
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG).apply { color=0x3320d68a; style=Paint.Style.FILL }
    @Volatile private var quad: DocumentQuad? = null
    @Volatile private var frameWidth=0
    @Volatile private var frameHeight=0
    @Volatile private var rotationDegrees=0
    fun update(q: DocumentQuad?, sourceWidth: Int, sourceHeight: Int, rotation: Int = 0) { quad=q; frameWidth=sourceWidth; frameHeight=sourceHeight; rotationDegrees=rotation; postInvalidateOnAnimation() }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val q=quad ?: return
        if(frameWidth<=0 || frameHeight<=0) return
        // Rotate analysis coordinates into display orientation, then apply FILL_CENTER scaling.
        val rotated = q.points().map { point -> when (rotationDegrees) {
            90 -> com.example.docscan.model.PointF2(frameHeight - point.y, point.x)
            180 -> com.example.docscan.model.PointF2(frameWidth - point.x, frameHeight - point.y)
            270 -> com.example.docscan.model.PointF2(point.y, frameWidth - point.x)
            else -> point
        } }
        val rw = if (rotationDegrees % 180 == 0) frameWidth else frameHeight
        val rh = if (rotationDegrees % 180 == 0) frameHeight else frameWidth
        val sx=width.toFloat()/rw; val sy=height.toFloat()/rh
        val scale=maxOf(sx,sy); val ox=(width-rw*scale)/2f; val oy=(height-rh*scale)/2f
        fun x(v:Float)=ox+v*scale; fun y(v:Float)=oy+v*scale
        val p=Path().apply { moveTo(x(rotated[0].x),y(rotated[0].y)); for (i in 1..3) lineTo(x(rotated[i].x),y(rotated[i].y)); close() }
        canvas.drawPath(p,shade); canvas.drawPath(p,line)
    }
}
''',

    'DocScanNative/app/src/main/java/com/example/docscan/engine/LiveQuadStabilizer.kt': r'''package com.example.docscan.engine

import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.PointF2
import kotlin.math.hypot

/** Temporal filter: smooths corner jitter while allowing genuine camera movement to catch up. */
class LiveQuadStabilizer {
    private var previous: DocumentQuad? = null
    private var missingFrames = 0

    fun update(current: DocumentQuad?, motionScore: Float = 0f): DocumentQuad? {
        if (current == null) {
            missingFrames++
            if (missingFrames > 5) previous = null
            return previous
        }
        missingFrames = 0
        val old = previous
        if (old == null) { previous = current; return current }
        val diagonal = hypot(current.tr.x-current.bl.x, current.tr.y-current.bl.y).coerceAtLeast(1f)
        val jump = old.maxCornerDistance(current) / diagonal
        // Large coherent motion: increase alpha; small jitter: stronger smoothing.
        val alpha = when {
            motionScore > 0.55f || jump > 0.12f -> 0.72f
            current.confidence < 0.58f -> 0.18f
            else -> 0.32f
        }
        fun mix(a: PointF2,b: PointF2)=PointF2(a.x+(b.x-a.x)*alpha,a.y+(b.y-a.y)*alpha)
        val result=DocumentQuad(mix(old.tl,current.tl),mix(old.tr,current.tr),mix(old.br,current.br),mix(old.bl,current.bl),current.confidence)
        previous=result
        return result
    }
    fun reset() { previous=null; missingFrames=0 }
}
''',

    'DocScanNative/app/src/main/java/com/example/docscan/engine/DocumentDetector.kt': r'''package com.example.docscan.engine

import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.PointF2
import kotlin.math.*
import java.util.ArrayDeque

/**
 * Pure Kotlin first-pass detector. Works on the Y (luma) plane of a YUV_420_888 frame.
 * It deliberately downsamples before edge analysis to keep camera analysis inexpensive.
 * This is an original implementation, not the decompiled source of the reference APK.
 */
class DocumentDetector(
    private val maxSide: Int = 360,
    private val edgePercentile: Float = 0.88f
) {
    data class Result(val quad: DocumentQuad, val sourceWidth: Int, val sourceHeight: Int, val quality: Float)
    private data class P(val x: Int, val y: Int)

    fun detect(y: ByteArray, width: Int, height: Int, rowStride: Int, pixelStride: Int = 1): Result? {
        if (width < 32 || height < 32 || y.isEmpty()) return null
        val scale = min(1f, maxSide.toFloat() / max(width, height))
        val w = max(24, (width * scale).roundToInt())
        val h = max(24, (height * scale).roundToInt())
        val gray = IntArray(w * h)
        for (dy in 0 until h) {
            val sy = min(height - 1, (dy / scale).toInt())
            for (dx in 0 until w) {
                val sx = min(width - 1, (dx / scale).toInt())
                val index = sy * rowStride + sx * pixelStride
                gray[dy * w + dx] = (y[index].toInt() and 0xff)
            }
        }
        val mag = sobel(gray, w, h)
        val threshold = percentile(mag, edgePercentile).coerceIn(18f, 110f)
        val edges = BooleanArray(w * h) { mag[it] >= threshold }
        // Close small gaps in paper outlines, then collect connected edge components.
        val closed = dilate(erode(dilate(edges, w, h), w, h), w, h)
        val components = components(closed, w, h)
        var best: DocumentQuad? = null
        var bestScore = 0f
        for (component in components) {
            if (component.size < (w * h * 0.002f).toInt()) continue
            val hull = convexHull(component)
            if (hull.size < 4) continue
            val quadSmall = extremaQuad(hull) ?: continue
            val quad = DocumentQuad(
                PointF2(quadSmall[0].x / scale, quadSmall[0].y / scale),
                PointF2(quadSmall[1].x / scale, quadSmall[1].y / scale),
                PointF2(quadSmall[2].x / scale, quadSmall[2].y / scale),
                PointF2(quadSmall[3].x / scale, quadSmall[3].y / scale)
            )
            if (!quad.isValid(width, height)) continue
            val areaRatio = quad.area() / (width * height).toFloat()
            val edgeSupport = edgeSupport(quadSmall, mag, w, h)
            val centerPenalty = centerPenalty(quad, width, height)
            val score = (areaRatio.coerceIn(0f, 1f) * 0.42f + edgeSupport * 0.48f + centerPenalty * 0.10f)
            if (score > bestScore) { bestScore = score; best = quad.copy(confidence = score.coerceIn(0f, 1f)) }
        }
        val found = best ?: return null
        return Result(found, width, height, bestScore)
    }

    private fun sobel(g: IntArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w*h)
        for (y in 1 until h-1) for (x in 1 until w-1) {
            val i = y*w+x
            val gx = -g[i-w-1] + g[i-w+1] - 2*g[i-1] + 2*g[i+1] - g[i+w-1] + g[i+w+1]
            val gy = -g[i-w-1] - 2*g[i-w] - g[i-w+1] + g[i+w-1] + 2*g[i+w] + g[i+w+1]
            out[i] = hypot(gx.toFloat(), gy.toFloat())
        }
        return out
    }
    private fun percentile(a: FloatArray, p: Float): Float {
        val sample = a.filter { it > 0f }.sorted()
        if (sample.isEmpty()) return 35f
        return sample[((sample.size - 1) * p).toInt().coerceIn(0, sample.lastIndex)]
    }
    private fun dilate(src: BooleanArray, w: Int, h: Int): BooleanArray {
        val out = BooleanArray(src.size)
        for (y in 1 until h-1) for (x in 1 until w-1) {
            var on = false
            loop@ for (dy in -1..1) for (dx in -1..1) if (src[(y+dy)*w+x+dx]) { on = true; break@loop }
            out[y*w+x] = on
        }
        return out
    }
    private fun erode(src: BooleanArray, w: Int, h: Int): BooleanArray {
        val out = BooleanArray(src.size)
        for (y in 1 until h-1) for (x in 1 until w-1) {
            var on = true
            loop@ for (dy in -1..1) for (dx in -1..1) if (!src[(y+dy)*w+x+dx]) { on = false; break@loop }
            out[y*w+x] = on
        }
        return out
    }
    private fun components(mask: BooleanArray, w: Int, h: Int): List<List<P>> {
        val seen = BooleanArray(mask.size); val result = ArrayList<List<P>>()
        val q = ArrayDeque<Int>()
        for (start in mask.indices) {
            if (!mask[start] || seen[start]) continue
            val pts = ArrayList<P>(); seen[start] = true; q.add(start)
            while (q.isNotEmpty()) {
                val i = q.removeFirst(); val x=i%w; val y=i/w; pts.add(P(x,y))
                for (dy in -1..1) for (dx in -1..1) {
                    val nx=x+dx; val ny=y+dy
                    if (nx in 0 until w && ny in 0 until h) {
                        val ni=ny*w+nx
                        if (mask[ni] && !seen[ni]) { seen[ni]=true; q.add(ni) }
                    }
                }
            }
            result.add(pts)
        }
        return result
    }
    private fun convexHull(points: List<P>): List<P> {
        val sorted = points.distinct().sortedWith(compareBy<P> { it.x }.thenBy { it.y })
        if (sorted.size <= 2) return sorted
        fun cross(o:P,a:P,b:P) = (a.x-o.x).toLong()*(b.y-o.y) - (a.y-o.y).toLong()*(b.x-o.x)
        val lower=ArrayList<P>(); for (p in sorted) { while(lower.size>=2 && cross(lower[lower.size-2],lower.last(),p)<=0) lower.removeAt(lower.lastIndex); lower.add(p) }
        val upper=ArrayList<P>(); for (p in sorted.asReversed()) { while(upper.size>=2 && cross(upper[upper.size-2],upper.last(),p)<=0) upper.removeAt(upper.lastIndex); upper.add(p) }
        lower.removeAt(lower.lastIndex); upper.removeAt(upper.lastIndex); return lower+upper
    }
    private fun extremaQuad(hull: List<P>): List<P>? {
        val tl = hull.minByOrNull { it.x + it.y } ?: return null
        val br = hull.maxByOrNull { it.x + it.y } ?: return null
        val tr = hull.maxByOrNull { it.x - it.y } ?: return null
        val bl = hull.minByOrNull { it.x - it.y } ?: return null
        val list = listOf(tl,tr,br,bl)
        if (list.distinct().size != 4) return null
        return list
    }
    private fun edgeSupport(q: List<P>, mag: FloatArray, w: Int, h: Int): Float {
        var sum=0f; var n=0
        for (side in 0..3) {
            val a=q[side]; val b=q[(side+1)%4]
            val steps=max(abs(b.x-a.x),abs(b.y-a.y)).coerceAtLeast(1)
            for (i in 0..steps step max(1,steps/40)) {
                val t=i.toFloat()/steps; val x=(a.x+(b.x-a.x)*t).roundToInt().coerceIn(0,w-1); val y=(a.y+(b.y-a.y)*t).roundToInt().coerceIn(0,h-1)
                sum += (mag[y*w+x]/900f).coerceIn(0f,1f); n++
            }
        }
        return if(n==0) 0f else sum/n
    }
    private fun centerPenalty(q: DocumentQuad, w:Int,h:Int):Float {
        val cx=q.points().map{it.x}.average().toFloat(); val cy=q.points().map{it.y}.average().toFloat()
        val d=hypot((cx-w/2f)/w,(cy-h/2f)/h)
        return (1f-d).coerceIn(0f,1f)
    }
}
''',

    'DocScanNative/app/src/main/java/com/example/docscan/MainActivity.kt': r'''package com.example.docscan

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.example.docscan.engine.DocumentDetector
import com.example.docscan.engine.LiveQuadStabilizer
import com.example.docscan.ui.QuadOverlayView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {
    private val executor=Executors.newSingleThreadExecutor()
    private val detector=DocumentDetector()
    private val stabilizer=LiveQuadStabilizer()
    private val analyzing=AtomicBoolean(false)
    private lateinit var previewView: PreviewView
    private lateinit var overlay: QuadOverlayView
    private lateinit var status: TextView
    private val permission=registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> if(granted) startCamera() else status.text="Cần quyền camera để quét tài liệu" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root=FrameLayout(this)
        previewView=PreviewView(this).apply { scaleType=PreviewView.ScaleType.FILL_CENTER }
        overlay=QuadOverlayView(this)
        status=TextView(this).apply { text="Đưa giấy vào khung hình"; textSize=16f; setTextColor(0xffffffff.toInt()); setPadding(32,48,32,24) }
        root.addView(previewView,FrameLayout.LayoutParams(-1,-1))
        root.addView(overlay,FrameLayout.LayoutParams(-1,-1))
        root.addView(status,FrameLayout.LayoutParams(-1,-2,android.view.Gravity.TOP))
        setContentView(root)
        if(ContextCompat.checkSelfPermission(this,Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED) startCamera() else permission.launch(Manifest.permission.CAMERA)
    }

    private fun startCamera() {
        val future=ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider=future.get()
            val preview=Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val analysis=ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setTargetResolution(android.util.Size(640,480))
                .build()
            analysis.setAnalyzer(executor) { image ->
                if(!analyzing.compareAndSet(false,true)) { image.close(); return@setAnalyzer }
                try {
                    val plane=image.planes[0]
                    val buffer=plane.buffer
                    val bytes=ByteArray(buffer.remaining()); buffer.get(bytes)
                    val result=detector.detect(bytes,image.width,image.height,plane.rowStride,plane.pixelStride)
                    val q=stabilizer.update(result?.quad)
                    runOnUiThread {
                        overlay.update(q,image.width,image.height,image.imageInfo.rotationDegrees)
                        status.text=if(q==null) "Đang tìm mép giấy…" else "Đã nhận diện tài liệu · ${(q.confidence*100).toInt()}%"
                    }
                } catch (_:Throwable) {
                    stabilizer.reset()
                } finally {
                    image.close(); analyzing.set(false)
                }
            }
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this,CameraSelector.DEFAULT_BACK_CAMERA,preview,analysis)
            } catch (e:Exception) { status.text="Không thể khởi động camera: ${e.message}" }
        },ContextCompat.getMainExecutor(this))
    }
    override fun onDestroy() { super.onDestroy(); executor.shutdown() }
}
''',

    'DocScanNative/app/build.gradle.kts': r'''plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.docscan"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.docscan"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.10.0")
    implementation("androidx.camera:camera-core:1.4.1")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")
}
''',

    'DocScanNative/gradle.properties': r'''org.gradle.jvmargs=-Xmx3g -Dfile.encoding=UTF-8
android.useAndroidX=true
kotlin.code.style=official
org.gradle.parallel=true
''',

    'DocScanNative/build.gradle.kts': r'''plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
}
''',

    'DocScanNative/settings.gradle.kts': r'''pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }
rootProject.name = "DocScanNative"
include(":app")
''',

}


def extract_project(destination=None):
    """Extract the embedded source files into a DocScanNative directory."""
    base = Path(__file__).resolve().parent if destination is None else Path(destination)
    for relative_name, content in PROJECT_FILES.items():
        target = base / relative_name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")
    return base / "DocScanNative"


if __name__ == "__main__":
    project = extract_project()
    print("Project source extracted to:", project)
    print("Files written:", len(PROJECT_FILES))
