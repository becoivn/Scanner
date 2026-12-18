package com.example.docscan.engine

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.camera.core.ImageProxy
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Image conversion, EXIF-aware scaling, disk-backed multi-page PDF streaming, and zero-permission
 * MediaStore / FileProvider helpers for captured and batch-imported scans.
 */
object ScanImageHelper {

    data class Yuv420Planes(
        val y: ByteArray,
        val u: ByteArray,
        val v: ByteArray,
        val width: Int,
        val height: Int,
        val uvRowStride: Int,
        val scaleToSource: Float = 1f
    )

    /**
     * Converts a Bitmap directly to compact YUV_420_888 planes sized at most [maxDim] on the
     * longest edge. Eliminates converting millions of pixels solely for DocumentDetector to
     * immediately downsample them (~8-10x faster on high-res photos).
     */
    fun bitmapToYuv420Scaled(bmp: Bitmap, maxDim: Int = 480): Yuv420Planes {
        val srcMax = max(bmp.width, bmp.height)
        if (srcMax <= maxDim) {
            return bitmapToYuv420(bmp)
        }
        val scale = maxDim.toFloat() / srcMax
        val dstW = max(32, (bmp.width * scale).roundToInt())
        val dstH = max(32, (bmp.height * scale).roundToInt())
        val scaled = Bitmap.createScaledBitmap(bmp, dstW, dstH, true)
        return try {
            val base = bitmapToYuv420(scaled)
            base.copy(scaleToSource = srcMax.toFloat() / max(dstW, dstH))
        } finally {
            if (scaled !== bmp && !scaled.isRecycled) scaled.recycle()
        }
    }

    fun bitmapToYuv420(bmp: Bitmap): Yuv420Planes {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val yPlane = ByteArray(w * h)
        val uvW = (w + 1) / 2
        val uvH = (h + 1) / 2
        val uPlane = ByteArray(uvW * uvH)
        val vPlane = ByteArray(uvW * uvH)
        val uSum = IntArray(uvW * uvH)
        val vSum = IntArray(uvW * uvH)
        val uvCnt = IntArray(uvW * uvH)

        for (py in 0 until h) {
            val rowOff = py * w
            val uvRow = (py shr 1) * uvW
            for (px in 0 until w) {
                val p = pixels[rowOff + px]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                yPlane[rowOff + px] = ((77 * r + 150 * g + 29 * b) shr 8).coerceIn(0, 255).toByte()
                val uvIdx = uvRow + (px shr 1)
                uSum[uvIdx] += (((-43 * r - 85 * g + 128 * b) shr 8) + 128).coerceIn(0, 255)
                vSum[uvIdx] += (((128 * r - 107 * g - 21 * b) shr 8) + 128).coerceIn(0, 255)
                uvCnt[uvIdx]++
            }
        }
        for (i in uPlane.indices) {
            val c = max(1, uvCnt[i])
            uPlane[i] = (uSum[i] / c).coerceIn(0, 255).toByte()
            vPlane[i] = (vSum[i] / c).coerceIn(0, 255).toByte()
        }
        return Yuv420Planes(yPlane, uPlane, vPlane, w, h, uvW)
    }

    fun bitmapToYPlane(bmp: Bitmap): ByteArray {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val yPlane = ByteArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            yPlane[i] = ((77 * r + 150 * g + 29 * b) shr 8).coerceIn(0, 255).toByte()
        }
        return yPlane
    }

    fun decodeUriScaled(context: Context, uri: Uri, maxDim: Int = 2400): Bitmap? {
        val orientation = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOpts)
        }
        val rawMax = max(boundsOpts.outWidth, boundsOpts.outHeight)
        if (rawMax <= 0) return null
        val sampleSize = computeInSampleSize(rawMax, maxDim)
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null

        val rotDeg = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        val scale = minOf(1f, maxDim.toFloat() / max(decoded.width, decoded.height))
        if (rotDeg == 0f && scale >= 0.99f) return decoded

        val matrix = Matrix().apply {
            if (rotDeg != 0f) postRotate(rotDeg)
            if (scale < 0.99f) postScale(scale, scale)
        }
        val transformed = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (transformed !== decoded) decoded.recycle()
        return transformed
    }

    fun rotateBitmap(bmp: Bitmap, degrees: Int): Bitmap {
        val norm = ((degrees % 360) + 360) % 360
        if (norm == 0) return bmp
        val matrix = Matrix().apply { postRotate(norm.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
    }

    fun imageProxyToBitmap(image: ImageProxy, maxDim: Int = 2400): Bitmap? {
        val buffer = image.planes[0].buffer
        buffer.rewind()
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)

        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        val sampleSize = computeInSampleSize(max(boundsOpts.outWidth, boundsOpts.outHeight), maxDim)
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null

        val rot = image.imageInfo.rotationDegrees
        val scale = minOf(1f, maxDim.toFloat() / max(decoded.width, decoded.height))
        if (rot == 0 && scale >= 0.99f) return decoded

        val matrix = Matrix().apply {
            if (rot != 0) postRotate(rot.toFloat())
            if (scale < 0.99f) postScale(scale, scale)
        }
        val transformed = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (transformed !== decoded) decoded.recycle()
        return transformed
    }

    private fun computeInSampleSize(rawMax: Int, targetMax: Int): Int {
        var sample = 1
        while (rawMax / (sample * 2) >= targetMax) {
            sample *= 2
        }
        return sample
    }

    /**
     * Saves the scanned bitmap to Pictures/DNScanner via MediaStore on Android 10+ (zero permissions),
     * or app-private scans folder on Android 7..9.
     */
    fun saveScan(context: Context, bmp: Bitmap): Boolean {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val filename = "DNScanner_$stamp.jpg"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/DNScanner")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            return try {
                resolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            } catch (_: Throwable) {
                resolver.delete(uri, null, null)
                false
            }
        }

        val dir = File(context.filesDir, "scans").apply { mkdirs() }
        val file = File(dir, filename)
        return try {
            FileOutputStream(file).use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun prepareShareUri(context: Context, bmp: Bitmap): Uri? {
        val dir = File(context.cacheDir, "shared").apply { mkdirs() }
        val file = File(dir, "dnscanner_share.jpg")
        return try {
            FileOutputStream(file).use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
            }
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Streams disk-cached JPEG files directly into a compact, sharp PDF 1.4 via `/Filter /DCTDecode`
     * (~10x smaller and ~10-15x faster than Android's built-in PdfDocument canvas rasterizer).
     */
    fun exportImageFilesToPdf(imageFiles: List<File>, out: OutputStream, a4Page: Boolean = true): Boolean {
        return FastPdfWriter.writeJpegFiles(imageFiles, out, a4Page = a4Page)
    }

    /**
     * Exports a list of scanned bitmaps into a compact JPEG-compressed multi-page PDF written to [out].
     */
    fun exportBitmapsToPdf(bitmaps: List<Bitmap>, out: OutputStream, a4Page: Boolean = true): Boolean {
        return FastPdfWriter.writeBitmaps(bitmaps, out, a4Page = a4Page, jpegQuality = 82)
    }

    fun saveScanPdfToCache(
        context: Context,
        bitmaps: List<Bitmap>,
        a4Page: Boolean = true,
        fileName: String? = null
    ): File? {
        val dir = File(context.cacheDir, "pdfs").apply { mkdirs() }
        val resolvedName = fileName?.takeIf { it.isNotBlank() } ?: PdfNameFormatter.nextFileName(context)
        val file = File(dir, resolvedName)
        return try {
            val ok = FileOutputStream(file).use { out -> exportBitmapsToPdf(bitmaps, out, a4Page) }
            if (ok) file else null
        } catch (_: Throwable) {
            null
        }
    }

    fun saveImageFilesPdfToCache(
        context: Context,
        imageFiles: List<File>,
        a4Page: Boolean = true,
        fileName: String? = null
    ): File? {
        val dir = File(context.cacheDir, "pdfs").apply { mkdirs() }
        val resolvedName = fileName?.takeIf { it.isNotBlank() } ?: PdfNameFormatter.nextFileName(context)
        val file = File(dir, resolvedName)
        return try {
            val ok = FileOutputStream(file).use { out -> exportImageFilesToPdf(imageFiles, out, a4Page) }
            if (ok) file else null
        } catch (_: Throwable) {
            null
        }
    }

    fun preparePdfShareUri(context: Context, pdfFile: File): Uri? {
        return try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", pdfFile)
        } catch (_: Throwable) {
            null
        }
    }
}
