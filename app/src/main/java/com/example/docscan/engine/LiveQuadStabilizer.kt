package com.example.docscan.engine

import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.PointF2
import kotlin.math.hypot
import kotlin.math.max

enum class TrackingState {
    SEARCHING,
    ACQUIRING,
    LOCKED,
    HOLDING
}

data class StabilizerOutput(
    val rawQuad: DocumentQuad?,
    val stabilizedQuad: DocumentQuad?,
    val state: TrackingState,
    val motionScore: Float,
    val holdFramesRemaining: Int,
    val stabilityScore: Float = 0f
)

/**
 * Temporal quad stabilizer:
 * - Uses global optical shift prediction (dx, dy) to cut panning lag without letting tremor leak.
 * - True zero-drift deadband when nearly stationary + per-corner outlier clamping when a single
 *   corner glitches toward an inner border or glare spot.
 * - Time-based [stabilityScore] accumulation (~650ms steady dwell) independent of 15/30/60fps rate.
 */
class LiveQuadStabilizer(
    private val maxHoldFramesStatic: Int = 6,
    private val maxHoldFramesMoving: Int = 3,
    private val requiredSwitchFrames: Int = 3,
    private val targetSteadyMs: Float = 650f
) {
    private var lockedQuad: DocumentQuad? = null
    private var pendingCandidate: DocumentQuad? = null
    private var pendingHits: Int = 0
    private var missingFrames: Int = 0
    private var steadyTimeMs: Float = 0f

    fun update(current: DocumentQuad?, motionScore: Float = 0f): DocumentQuad? =
        updateDetailed(current, motionScore).stabilizedQuad

    fun updateDetailed(
        current: DocumentQuad?,
        motionScore: Float = 0f,
        antiShakeMode: Boolean = false,
        shiftX: Float = 0f,
        shiftY: Float = 0f,
        frameIntervalMs: Long = 38L
    ): StabilizerOutput {
        val motion = motionScore.coerceIn(0f, 1f)
        val dtMs = frameIntervalMs.coerceIn(8L, 120L).toFloat()
        val raw = current?.normalizedOrder()

        if (raw == null) {
            return handleMissingDetection(motion, antiShakeMode, shiftX, shiftY, dtMs)
        }

        missingFrames = 0
        val currentLocked = lockedQuad

        if (currentLocked == null) {
            steadyTimeMs = 0f
            if (raw.confidence >= 0.64f) {
                lockedQuad = raw
                pendingCandidate = null
                pendingHits = 0
                return StabilizerOutput(raw, raw, TrackingState.LOCKED, motion, 0, 0.06f)
            }
            val pending = pendingCandidate
            if (pending != null && normalizedJump(pending, raw) <= 0.16f) {
                pendingHits++
                val blended = blendQuadsPerCorner(pending, raw, motion, antiShakeMode)
                if (pendingHits >= 2) {
                    lockedQuad = blended
                    pendingCandidate = null
                    pendingHits = 0
                    return StabilizerOutput(raw, blended, TrackingState.LOCKED, motion, 0, 0.06f)
                }
                pendingCandidate = blended
                return StabilizerOutput(raw, blended, TrackingState.ACQUIRING, motion, 0, 0f)
            } else {
                pendingCandidate = raw
                pendingHits = 1
                return StabilizerOutput(raw, null, TrackingState.ACQUIRING, motion, 0, 0f)
            }
        }

        // Apply optical shift prediction when panning smoothly so rapid motion doesn't trigger false rejections.
        val predicted = if (absShiftExceeds(shiftX, shiftY, 1.5f)) {
            translateQuad(currentLocked, shiftX, shiftY)
        } else {
            currentLocked
        }

        val jump = normalizedJump(predicted, raw)
        val maxPlausibleJump = 0.18f + motion * 0.28f

        if (jump > maxPlausibleJump) {
            steadyTimeMs = (steadyTimeMs - dtMs * 2.5f).coerceAtLeast(0f)
            val pending = pendingCandidate
            if (pending != null && normalizedJump(pending, raw) <= 0.15f) {
                pendingHits++
                pendingCandidate = blendQuadsPerCorner(pending, raw, motion, antiShakeMode)
            } else {
                pendingCandidate = raw
                pendingHits = 1
            }

            val switchThreshold = if (raw.confidence >= 0.78f && motion > 0.45f) 2 else requiredSwitchFrames
            if (pendingHits >= switchThreshold) {
                val accepted = pendingCandidate ?: raw
                lockedQuad = accepted
                pendingCandidate = null
                pendingHits = 0
                steadyTimeMs = dtMs
                return StabilizerOutput(raw, accepted, TrackingState.LOCKED, motion, 0, (steadyTimeMs / targetSteadyMs).coerceIn(0f, 1f))
            }

            return StabilizerOutput(
                rawQuad = raw,
                stabilizedQuad = currentLocked,
                state = TrackingState.HOLDING,
                motionScore = motion,
                holdFramesRemaining = 1,
                stabilityScore = (steadyTimeMs / targetSteadyMs).coerceIn(0f, 1f)
            )
        }

        pendingCandidate = null
        pendingHits = 0

        val stabilized = blendQuadsPerCorner(predicted, raw, motion, antiShakeMode)
        lockedQuad = stabilized

        val stabilizedShift = normalizedJump(currentLocked, stabilized)
        val steadyMotionCeiling = if (antiShakeMode) 0.22f else 0.16f
        if (motion < steadyMotionCeiling && stabilizedShift < 0.012f && raw.confidence >= 0.62f) {
            steadyTimeMs = (steadyTimeMs + dtMs).coerceAtMost(targetSteadyMs)
        } else if (motion > 0.35f || stabilizedShift > 0.03f) {
            steadyTimeMs = (steadyTimeMs - dtMs * 4f).coerceAtLeast(0f)
        }

        return StabilizerOutput(
            rawQuad = raw,
            stabilizedQuad = stabilized,
            state = TrackingState.LOCKED,
            motionScore = motion,
            holdFramesRemaining = 0,
            stabilityScore = (steadyTimeMs / targetSteadyMs).coerceIn(0f, 1f)
        )
    }

    private fun handleMissingDetection(
        motion: Float,
        antiShakeMode: Boolean,
        shiftX: Float,
        shiftY: Float,
        dtMs: Float
    ): StabilizerOutput {
        val currentLocked = lockedQuad
        pendingCandidate = null
        pendingHits = 0
        steadyTimeMs = (steadyTimeMs - dtMs * 2f).coerceAtLeast(0f)

        if (currentLocked == null) {
            missingFrames = 0
            return StabilizerOutput(null, null, TrackingState.SEARCHING, motion, 0, 0f)
        }

        missingFrames++
        val staticHold = if (antiShakeMode) maxHoldFramesStatic + 6 else maxHoldFramesStatic
        val maxHold = if (motion > 0.45f) maxHoldFramesMoving else staticHold
        if (missingFrames > maxHold) {
            lockedQuad = null
            missingFrames = 0
            steadyTimeMs = 0f
            return StabilizerOutput(null, null, TrackingState.SEARCHING, motion, 0, 0f)
        }

        val decayedConfidence = (currentLocked.confidence * 0.94f).coerceAtLeast(0.35f)
        val shifted = if (absShiftExceeds(shiftX, shiftY, 1.5f)) {
            translateQuad(currentLocked, shiftX * 0.7f, shiftY * 0.7f)
        } else {
            currentLocked
        }
        val held = shifted.copy(confidence = decayedConfidence)
        lockedQuad = held
        return StabilizerOutput(
            rawQuad = null,
            stabilizedQuad = held,
            state = TrackingState.HOLDING,
            motionScore = motion,
            holdFramesRemaining = (maxHold - missingFrames).coerceAtLeast(0),
            stabilityScore = 0f
        )
    }

    private fun computeCornerAlpha(
        cornerDispNorm: Float,
        medianDispNorm: Float,
        motion: Float,
        confidence: Float,
        antiShakeMode: Boolean
    ): Float {
        // True zero-update deadband for sub-tremor micro-jitter when nearly stationary.
        val hardDeadband = if (antiShakeMode) 0.0115f else 0.0055f
        val deadbandMotion = if (antiShakeMode) 0.24f else 0.16f
        if (motion < deadbandMotion && cornerDispNorm < hardDeadband) {
            return 0f
        }
        // Soft deadband transition just above hardDeadband
        val softDeadband = hardDeadband * 1.45f
        if (motion < deadbandMotion && cornerDispNorm < softDeadband) {
            return if (antiShakeMode) 0.025f else 0.045f
        }

        val speedSignal = (cornerDispNorm * 9.5f + motion * 0.85f).coerceIn(0f, 1f)
        val base = 0.08f + speedSignal * 0.44f + speedSignal * speedSignal * 0.30f
        val confWeight = (0.85f + 0.22f * confidence).coerceIn(0.82f, 1.06f)
        var alpha = (base * confWeight).coerceIn(0.025f, 0.84f)

        // Single-corner outlier damping: if 3 corners are calm and 1 corner spikes (e.g. glare/inner border), damp it heavily.
        if (motion < 0.32f && cornerDispNorm > max(0.055f, medianDispNorm * 3.4f)) {
            alpha *= 0.18f
        }
        return alpha
    }

    private fun normalizedJump(a: DocumentQuad, b: DocumentQuad): Float {
        val diagA = hypot(a.tr.x - a.bl.x, a.tr.y - a.bl.y)
        val diagB = hypot(b.tr.x - b.bl.x, b.tr.y - b.bl.y)
        val scale = ((diagA + diagB) * 0.5f).coerceAtLeast(1f)
        return a.maxCornerDistance(b) / scale
    }

    private fun blendQuadsPerCorner(
        old: DocumentQuad,
        target: DocumentQuad,
        motion: Float,
        antiShakeMode: Boolean
    ): DocumentQuad {
        val diag = hypot(target.tr.x - target.bl.x, target.tr.y - target.bl.y).coerceAtLeast(1f)
        val d0 = hypot(target.tl.x - old.tl.x, target.tl.y - old.tl.y) / diag
        val d1 = hypot(target.tr.x - old.tr.x, target.tr.y - old.tr.y) / diag
        val d2 = hypot(target.br.x - old.br.x, target.br.y - old.br.y) / diag
        val d3 = hypot(target.bl.x - old.bl.x, target.bl.y - old.bl.y) / diag
        val sorted = floatArrayOf(d0, d1, d2, d3).apply { sort() }
        val medianDisp = (sorted[1] + sorted[2]) * 0.5f

        fun mixCorner(a: PointF2, b: PointF2, d: Float): PointF2 {
            val alpha = computeCornerAlpha(d, medianDisp, motion, target.confidence, antiShakeMode)
            return if (alpha <= 0f) a else PointF2(a.x + (b.x - a.x) * alpha, a.y + (b.y - a.y) * alpha)
        }

        val blendedConfidence = old.confidence + (target.confidence - old.confidence) * 0.35f
        return DocumentQuad(
            tl = mixCorner(old.tl, target.tl, d0),
            tr = mixCorner(old.tr, target.tr, d1),
            br = mixCorner(old.br, target.br, d2),
            bl = mixCorner(old.bl, target.bl, d3),
            confidence = blendedConfidence.coerceIn(0f, 1f),
            sideScores = target.sideScores
        )
    }

    private fun translateQuad(q: DocumentQuad, dx: Float, dy: Float): DocumentQuad =
        DocumentQuad(
            tl = PointF2(q.tl.x + dx, q.tl.y + dy),
            tr = PointF2(q.tr.x + dx, q.tr.y + dy),
            br = PointF2(q.br.x + dx, q.br.y + dy),
            bl = PointF2(q.bl.x + dx, q.bl.y + dy),
            confidence = q.confidence,
            sideScores = q.sideScores
        )

    private fun absShiftExceeds(dx: Float, dy: Float, threshold: Float): Boolean =
        dx * dx + dy * dy >= threshold * threshold

    fun reset() {
        lockedQuad = null
        pendingCandidate = null
        pendingHits = 0
        missingFrames = 0
        steadyTimeMs = 0f
    }
}
