package com.example.docscan.engine

import kotlin.math.abs

/**
 * Lightweight zero-allocation motion estimator operating on the Y (luma) plane.
 * Samples a fixed 24x18 grid and compensates for global auto-exposure brightness shifts
 * before computing normalized motion intensity in [0f..1f].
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
    ): Float {
        if (width < gridCols || height < gridRows || y.isEmpty()) return 0f
        val requiredLast = (height - 1) * rowStride + (width - 1) * pixelStride
        if (requiredLast >= y.size || rowStride < width * pixelStride) return 0f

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
            return 0f
        }

        var prevSum = 0L
        for (i in 0 until sampleCount) {
            prevSum += prevSamples[i]
        }
        // Compensate global auto-exposure/flicker brightness offset so only structural motion counts.
        val meanDelta = ((currSum - prevSum) / sampleCount).toInt()

        var sad = 0L
        for (i in 0 until sampleCount) {
            sad += abs((currSamples[i] - meanDelta) - prevSamples[i])
        }

        val tmp = prevSamples
        prevSamples = currSamples
        currSamples = tmp

        val meanAbsDiff = sad.toFloat() / sampleCount
        return ((meanAbsDiff - 2.2f) / 20f).coerceIn(0f, 1f)
    }

    fun reset() {
        hasPrev = false
    }
}
