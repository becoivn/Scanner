package com.example.docscan.model

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class PreviewScaleMode {
    FILL_CENTER,
    FIT_CENTER
}

/** Integer crop rectangle inside the raw ImageAnalysis buffer. */
data class CropBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(1)
    val height: Int get() = (bottom - top).coerceAtLeast(1)
}

data class FrameMappingSpec(
    val frameWidth: Int,
    val frameHeight: Int,
    val crop: CropBounds,
    val rotationDegrees: Int,
    val viewWidth: Int,
    val viewHeight: Int,
    val isMirrored: Boolean = false,
    val scaleMode: PreviewScaleMode = PreviewScaleMode.FILL_CENTER
)

/**
 * Pure Kotlin coordinate mapper between CameraX ImageAnalysis buffer coordinates
 * (or still test-photo coordinates) and View / captured-Bitmap coordinates.
 */
object CoordinateMapper {

    fun mapPoint(point: PointF2, spec: FrameMappingSpec): PointF2 {
        val cw = spec.crop.width.toFloat()
        val ch = spec.crop.height.toFloat()
        val cx = point.x - spec.crop.left
        val cy = point.y - spec.crop.top

        val normRot = ((spec.rotationDegrees % 360) + 360) % 360
        var rx: Float
        var ry: Float
        val rw: Float
        val rh: Float

        when (normRot) {
            90 -> {
                rx = ch - cy
                ry = cx
                rw = ch
                rh = cw
            }
            180 -> {
                rx = cw - cx
                ry = ch - cy
                rw = cw
                rh = ch
            }
            270 -> {
                rx = cy
                ry = cw - cx
                rw = ch
                rh = cw
            }
            else -> {
                rx = cx
                ry = cy
                rw = cw
                rh = ch
            }
        }

        if (spec.isMirrored) {
            rx = rw - rx
        }

        val sx = spec.viewWidth.toFloat() / rw
        val sy = spec.viewHeight.toFloat() / rh
        val scale = when (spec.scaleMode) {
            PreviewScaleMode.FILL_CENTER -> max(sx, sy)
            PreviewScaleMode.FIT_CENTER -> min(sx, sy)
        }
        val ox = (spec.viewWidth - rw * scale) * 0.5f
        val oy = (spec.viewHeight - rh * scale) * 0.5f

        return PointF2(ox + rx * scale, oy + ry * scale)
    }

    fun mapQuad(quad: DocumentQuad, spec: FrameMappingSpec): DocumentQuad = DocumentQuad(
        tl = mapPoint(quad.tl, spec),
        tr = mapPoint(quad.tr, spec),
        br = mapPoint(quad.br, spec),
        bl = mapPoint(quad.bl, spec),
        confidence = quad.confidence,
        sideScores = quad.sideScores
    )

    /**
     * Maps a quad locked in CameraX [ImageAnalysis] buffer coordinates onto an upright captured
     * [ImageCapture] Bitmap. Automatically detects whether the captured JPEG represents the full
     * sensor aspect ratio (standard CameraX behavior even with a UseCaseGroup ViewPort) or was
     * pre-cropped to [cropBounds], avoiding vertical stretching on tall screens.
     */
    fun mapAnalysisQuadToBitmap(
        quad: DocumentQuad,
        frameWidth: Int,
        frameHeight: Int,
        cropBounds: CropBounds,
        rotationDegrees: Int,
        bitmapWidth: Int,
        bitmapHeight: Int
    ): DocumentQuad {
        val normRot = ((rotationDegrees % 360) + 360) % 360
        val rotFullW = if (normRot == 90 || normRot == 270) frameHeight.toFloat() else frameWidth.toFloat()
        val rotFullH = if (normRot == 90 || normRot == 270) frameWidth.toFloat() else frameHeight.toFloat()
        val rotCropW = if (normRot == 90 || normRot == 270) cropBounds.height.toFloat() else cropBounds.width.toFloat()
        val rotCropH = if (normRot == 90 || normRot == 270) cropBounds.width.toFloat() else cropBounds.height.toFloat()

        val bmpAspect = bitmapWidth.toFloat() / bitmapHeight.coerceAtLeast(1)
        val fullAspect = rotFullW / rotFullH.coerceAtLeast(1f)
        val cropAspect = rotCropW / rotCropH.coerceAtLeast(1f)

        val useCrop = abs(bmpAspect - cropAspect) + 0.04f < abs(bmpAspect - fullAspect)
        val spec = FrameMappingSpec(
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            crop = if (useCrop) cropBounds else CropBounds(0, 0, frameWidth, frameHeight),
            rotationDegrees = rotationDegrees,
            viewWidth = bitmapWidth,
            viewHeight = bitmapHeight,
            isMirrored = false,
            scaleMode = if (useCrop) PreviewScaleMode.FILL_CENTER else PreviewScaleMode.FIT_CENTER
        )
        return mapQuad(quad, spec).normalizedOrder()
    }

    /**
     * Reconciles a still-frame detection with the already-locked live preview quad.
     * Prevents cold still-frame edge drift or inward vertical shrinkage when the live scanner
     * already locked accurately onto the document edges.
     */
    fun chooseCaptureQuad(
        mappedLiveQuad: DocumentQuad?,
        stillQuad: DocumentQuad?,
        bitmapWidth: Int,
        bitmapHeight: Int,
        isPinned: Boolean
    ): DocumentQuad? {
        if (mappedLiveQuad == null) return stillQuad
        if (isPinned || stillQuad == null) return mappedLiveQuad

        val diag = hypot(bitmapWidth.toFloat(), bitmapHeight.toFloat()).coerceAtLeast(1f)
        val shiftFrac = stillQuad.maxCornerDistance(mappedLiveQuad) / diag
        val liveArea = mappedLiveQuad.area().coerceAtLeast(1f)
        val stillArea = stillQuad.area()
        val keepsExtent = stillArea >= liveArea * 0.96f && stillArea <= liveArea * 1.08f
        val comparableConf = stillQuad.confidence >= mappedLiveQuad.confidence - 0.04f

        return if (shiftFrac <= 0.03f && keepsExtent && comparableConf) {
            stillQuad
        } else {
            mappedLiveQuad
        }
    }
}
