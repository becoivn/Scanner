package com.example.docscan.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.example.docscan.model.BatchPage
import com.example.docscan.model.DocumentQuad
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.max

/**
 * Manages disk-backed scan batch pages so importing or capturing unlimited photos
 * stays within tight RAM bounds.
 */
object BatchSessionRepository {

    private const val DIR_NAME = "batch_pages"

    fun sessionDir(context: Context): File =
        File(context.cacheDir, DIR_NAME).apply { mkdirs() }

    fun clearSession(context: Context) {
        sessionDir(context).listFiles()?.forEach { runCatching { it.delete() } }
    }

    fun deletePageFiles(page: BatchPage) {
        runCatching { File(page.rawImagePath).delete() }
        runCatching { File(page.processedImagePath).delete() }
    }

    /**
     * Imports a photo [uri], detects its 4 document corners automatically, flattens & filters it,
     * and stores both raw and processed JPEGs on disk before returning [BatchPage].
     */
    fun createPageFromUri(
        context: Context,
        uri: Uri,
        detector: DocumentDetector,
        defaultFilter: ScanFilterMode,
        autoFlatten: Boolean,
        forceA4: Boolean
    ): BatchPage? {
        val rawBmp = ScanImageHelper.decodeUriScaled(context, uri, maxDim = 1440) ?: return null
        return try {
            val yuv = ScanImageHelper.bitmapToYuv420(rawBmp)
            val detected = detector.detect(
                y = yuv.y,
                width = yuv.width,
                height = yuv.height,
                rowStride = yuv.width,
                u = yuv.u,
                v = yuv.v,
                uvRowStride = yuv.uvRowStride,
                uvPixelStride = 1
            )?.quad
            createPageFromBitmap(
                context = context,
                rawBmp = rawBmp,
                detectedQuad = detected,
                defaultFilter = defaultFilter,
                autoFlatten = autoFlatten,
                forceA4 = forceA4
            )
        } finally {
            if (!rawBmp.isRecycled) rawBmp.recycle()
        }
    }

    /**
     * Creates a disk-backed [BatchPage] from an already-decoded [rawBmp] (for example, Camera capture).
     * Caller retains lifecycle of [rawBmp] or may recycle after return.
     */
    fun createPageFromBitmap(
        context: Context,
        rawBmp: Bitmap,
        detectedQuad: DocumentQuad?,
        defaultFilter: ScanFilterMode,
        autoFlatten: Boolean,
        forceA4: Boolean
    ): BatchPage? {
        val dir = sessionDir(context)
        val id = UUID.randomUUID().toString()
        val rawFile = File(dir, "${id}_raw.jpg")
        val procFile = File(dir, "${id}_proc.jpg")
        val savedRaw = saveJpeg(rawBmp, rawFile, quality = 94)
        if (!savedRaw) return null

        val page = BatchPage(
            id = id,
            rawImagePath = rawFile.absolutePath,
            processedImagePath = procFile.absolutePath,
            quad = detectedQuad,
            autoFlatten = autoFlatten,
            forceA4 = forceA4,
            rotationDegrees = 0,
            filterMode = defaultFilter,
            revision = System.nanoTime()
        )
        renderProcessedFromRaw(rawBmp, page)
        return page
    }

    /** Re-renders the processed output JPEG from [page.rawImagePath] using its current crop/rotate/filter settings. */
    fun rerenderPage(page: BatchPage): BatchPage {
        val rawBmp = BitmapFactory.decodeFile(page.rawImagePath) ?: return page
        return try {
            renderProcessedFromRaw(rawBmp, page)
            page.copy(revision = System.nanoTime())
        } finally {
            if (!rawBmp.isRecycled) rawBmp.recycle()
        }
    }

    fun loadDisplayBitmap(path: String, maxDim: Int = 1280): Bitmap? {
        val f = File(path)
        if (!f.exists()) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        val rawMax = max(opts.outWidth, opts.outHeight)
        if (rawMax <= 0) return null
        var sample = 1
        while (rawMax / (sample * 2) >= maxDim) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(path, decodeOpts)
    }

    fun loadRawBitmap(page: BatchPage): Bitmap? =
        BitmapFactory.decodeFile(page.rawImagePath)

    private fun renderProcessedFromRaw(rawBmp: Bitmap, page: BatchPage) {
        val warped = when {
            page.autoFlatten && page.quad != null ->
                PerspectiveWarper.warpQuad(rawBmp, page.quad, maxOutputSide = 1600, forceA4 = page.forceA4)
            page.forceA4 ->
                PerspectiveWarper.fitFullFrameA4(rawBmp, maxOutputSide = 1600)
            else ->
                rawBmp.copy(Bitmap.Config.ARGB_8888, false)
        }
        val rotated = ScanImageHelper.rotateBitmap(warped, page.rotationDegrees)
        if (rotated !== warped) warped.recycle()

        val filtered = PerspectiveWarper.applyFilter(rotated, page.filterMode)
        if (filtered !== rotated) rotated.recycle()

        saveJpeg(filtered, File(page.processedImagePath), quality = 92)
        if (!filtered.isRecycled) filtered.recycle()
    }

    private fun saveJpeg(bmp: Bitmap, target: File, quality: Int): Boolean {
        return try {
            FileOutputStream(target).use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }
}
