package com.example.docscan.engine

import kotlin.math.abs

data class MotionEstimate(
    val score: Float,
    val dx: Float,
    val dy: Float
)

/**
 * Lightweight zero-allocation motion & translation estimator operating on the Y (luma) plane.
 * Samples a fixed 24x18 grid, compensates for global auto-exposure brightness shifts,
 * and estimates global frame-to-frame translation (dx, dy) via fast sub-grid block matching.
 */
class MotionEstimator(
    private val gridCols: Int = 24,
    private val gridRows: Int = 18
) {
    private val sampleCount = gridCols * gridRows
    private var prevSamples = IntArray(sampleCount)
    private var currSamples = IntArray(sampleCount)
    private var hasPrev = false

    fun computeMotionDiff(
        y: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int = 1
    ): Float = estimateMotion(y, width, height, rowStride, pixelStride).score

    fun estimateMotion(
        y: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int = 1
    ): MotionEstimate {
        if (width < gridCols || height < gridRows || y.isEmpty()) return MotionEstimate(0f, 0f, 0f)
        val requiredLast = (height - 1) * rowStride + (width - 1) * pixelStride
        if (requiredLast >= y.size || rowStride < width * pixelStride) return MotionEstimate(0f, 0f, 0f)

        var currSum = 0L
        var idx = 0
        for (gy in 0 until gridRows) {
            val sy = ((gy + 0.5f) / gridRows * height).toInt().coerceIn(0, height - 1)
            val rowBase = sy * rowStride
            for (gx in 0 until gridCols) {
                val sx = ((gx + 0.5f) / gridCols * width).toInt().coerceIn(0, width - 1)
                val luma = y[rowBase + sx * pixelStride].toInt() and 0xFF
                currSamples[idx++] = luma
                currSum += luma
            }
        }

        if (!hasPrev) {
            val tmp = prevSamples
            prevSamples = currSamples
            currSamples = tmp
            hasPrev = true
            return MotionEstimate(0f, 0f, 0f)
        }

        var prevSum = 0L
        for (i in 0 until sampleCount) {
            prevSum += prevSamples[i]
        }
        val meanDelta = ((currSum - prevSum) / sampleCount).toInt()

        var zeroSad = 0L
        for (i in 0 until sampleCount) {
            zeroSad += abs((currSamples[i] - meanDelta) - prevSamples[i])
        }

        val (estDx, estDy) = estimateTranslationPixels(width, height, meanDelta)

        val tmp = prevSamples
        prevSamples = currSamples
        currSamples = tmp

        val meanAbsDiff = zeroSad.toFloat() / sampleCount
        val score = ((meanAbsDiff - 2.2f) / 20f).coerceIn(0f, 1f)
        return MotionEstimate(score, estDx, estDy)
    }

    private fun estimateTranslationPixels(width: Int, height: Int, meanDelta: Int): Pair<Float, Float> {
        val margin = 2
        val sadGrid = FloatArray(25) // 5x5 offsets in -2..+2
        var bestOx = 0
        var bestOy = 0
        var bestSad = Float.POSITIVE_INFINITY
        var zeroShiftSad = 0f

        for (oy in -margin..margin) {
            for (ox in -margin..margin) {
                var sad = 0L
                var count = 0
                for (gy in margin until gridRows - margin) {
                    val cRow = gy * gridCols
                    val pRow = (gy - oy) * gridCols
                    for (gx in margin until gridCols - margin) {
                        val currVal = currSamples[cRow + gx] - meanDelta
                        val prevVal = prevSamples[pRow + (gx - ox)]
                        sad += abs(currVal - prevVal)
                        count++
                    }
                }
                val normSad = if (count > 0) sad.toFloat() / count else Float.POSITIVE_INFINITY
                sadGrid[(oy + margin) * 5 + (ox + margin)] = normSad
                if (ox == 0 && oy == 0) zeroShiftSad = normSad
                if (normSad < bestSad) {
                    bestSad = normSad
                    bestOx = ox
                    bestOy = oy
                }
            }
        }

        // Only emit translation vector if shifted match meaningfully improves over stationary SAD.
        if (bestOx == 0 && bestOy == 0 || zeroShiftSad <= 1.5f || bestSad >= zeroShiftSad * 0.84f) {
            return 0f to 0f
        }

        var subOx = bestOx.toFloat()
        var subOy = bestOy.toFloat()
        if (bestOx in -1..1) {
            val left = sadGrid[(bestOy + margin) * 5 + (bestOx - 1 + margin)]
            val right = sadGrid[(bestOy + margin) * 5 + (bestOx + 1 + margin)]
            val denom = left - 2f * bestSad + right
            if (denom > 1e-3f) subOx += (0.5f * (left - right) / denom).coerceIn(-0.5f, 0.5f)
        }
        if (bestOy in -1..1) {
            val up = sadGrid[(bestOy - 1 + margin) * 5 + (bestOx + margin)]
            val down = sadGrid[(bestOy + 1 + margin) * 5 + (bestOx + margin)]
            val denom = up - 2f * bestSad + down
            if (denom > 1e-3f) subOy += (0.5f * (up - down) / denom).coerceIn(-0.5f, 0.5f)
        }

        val cellW = width.toFloat() / gridCols
        val cellH = height.toFloat() / gridRows
        return (subOx * cellW) to (subOy * cellH)
    }

    fun reset() {
        hasPrev = false
    }
}
