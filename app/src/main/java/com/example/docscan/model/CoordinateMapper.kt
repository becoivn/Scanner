package com.example.docscan.model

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
 * (or still test-photo coordinates) and View coordinates under FILL_CENTER or FIT_CENTER.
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
}
