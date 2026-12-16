package com.example.docscan

import com.example.docscan.engine.DocumentDetector
import com.example.docscan.model.QuadMetrics
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/**
 * Real-world-style ground-truth evaluation benchmark reading clean unannotated PNG images
 * + manifest.json corner coordinates. Reports per-scenario localization error (px & % of diagonal),
 * IoU, false-positive rate, and inference latency.
 */
class GroundTruthBenchmarkTest {

    @Test
    fun `evaluate ground-truth corpus accuracy and false positives`() {
        val dir = GroundTruthCorpus.ensureDefaultCorpusOnDisk()
        val samples = GroundTruthCorpus.loadSamples(dir)
        val positives = samples.filter { it.expectedQuad != null }
        val negatives = samples.filter { it.expectedQuad == null }

        val detector = DocumentDetector()
        // Warm up JIT
        val warmupFrame = GroundTruthCorpus.decodeImageToYuv420(positives.first().imageFile)
        repeat(3) {
            detector.detect(
                y = warmupFrame.y,
                width = warmupFrame.width,
                height = warmupFrame.height,
                rowStride = warmupFrame.width,
                u = warmupFrame.u,
                v = warmupFrame.v,
                uvRowStride = warmupFrame.uvRowStride,
                uvPixelStride = warmupFrame.uvPixelStride
            )
        }

        val latenciesMs = ArrayList<Double>(samples.size)
        var tp = 0
        var totalIou = 0f
        var totalMeanErrPx = 0f
        var worstErrPx = 0f
        val failures = ArrayList<String>()

        for (sample in positives) {
            val frame = GroundTruthCorpus.decodeImageToYuv420(sample.imageFile)
            val expected = sample.expectedQuad!!
            val diag = hypot(frame.width.toFloat(), frame.height.toFloat())

            val t0 = System.nanoTime()
            val result = detector.detect(
                y = frame.y,
                width = frame.width,
                height = frame.height,
                rowStride = frame.width,
                pixelStride = 1,
                u = frame.u,
                v = frame.v,
                uvRowStride = frame.uvRowStride,
                uvPixelStride = frame.uvPixelStride
            )
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            latenciesMs.add(ms)

            if (result == null) {
                failures.add("${sample.id} [${sample.category}]: MISSED (null)")
                println("[GT POS] ${sample.id} (${sample.category}): MISSED time=${"%.2f".format(ms)}ms")
                continue
            }

            val iou = QuadMetrics.iou(expected, result.quad)
            val meanErr = QuadMetrics.meanCornerError(expected, result.quad)
            val maxErr = QuadMetrics.maxCornerError(expected, result.quad)
            val pctDiag = (meanErr / diag) * 100f
            totalIou += iou
            totalMeanErrPx += meanErr
            if (maxErr > worstErrPx) worstErrPx = maxErr

            if (iou >= 0.88f && maxErr <= 18f) {
                tp++
            } else {
                failures.add("${sample.id} [${sample.category}]: IoU=${"%.3f".format(iou)}, meanErr=${"%.1f".format(meanErr)}px, maxErr=${"%.1f".format(maxErr)}px")
            }

            println(
                "[GT POS] ${sample.id} (${sample.category}): IoU=${"%.3f".format(iou)} " +
                    "meanErr=${"%.2f".format(meanErr)}px (${"%.2f".format(pctDiag)}%diag) " +
                    "maxErr=${"%.2f".format(maxErr)}px conf=${"%.2f".format(result.quality)} time=${"%.2f".format(ms)}ms"
            )
        }

        var fp = 0
        for (sample in negatives) {
            val frame = GroundTruthCorpus.decodeImageToYuv420(sample.imageFile)
            val t0 = System.nanoTime()
            val result = detector.detect(
                y = frame.y,
                width = frame.width,
                height = frame.height,
                rowStride = frame.width,
                pixelStride = 1,
                u = frame.u,
                v = frame.v,
                uvRowStride = frame.uvRowStride,
                uvPixelStride = frame.uvPixelStride
            )
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            latenciesMs.add(ms)
            if (result != null) {
                fp++
                failures.add("${sample.id}: FALSE_POSITIVE conf=${"%.2f".format(result.quality)}")
            }
            println("[GT NEG] ${sample.id}: detected=${result != null} time=${"%.2f".format(ms)}ms")
        }

        latenciesMs.sort()
        val meanMs = latenciesMs.average()
        val p95Ms = latenciesMs[((latenciesMs.size - 1) * 0.95).toInt()]
        val tpr = tp.toFloat() / positives.size
        val meanIou = totalIou / positives.size
        val avgMeanErr = totalMeanErrPx / positives.size

        println(
            "[GT SUMMARY] TPR=${"%.1f".format(tpr * 100)}% ($tp/${positives.size}) " +
                "FPR=${"%.1f".format((fp.toFloat() / negatives.size) * 100)}% ($fp/${negatives.size}) " +
                "MeanIoU=${"%.3f".format(meanIou)} AvgMeanErr=${"%.2f".format(avgMeanErr)}px " +
                "WorstMaxErr=${"%.2f".format(worstErrPx)}px MeanLatency=${"%.2f".format(meanMs)}ms P95=${"%.2f".format(p95Ms)}ms"
        )

        assertTrue("Ground-truth failures:\n${failures.joinToString("\n")}", failures.isEmpty())
    }
}
