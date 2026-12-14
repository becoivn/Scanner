package com.example.docscan.engine

import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.PointF2
import kotlin.math.hypot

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
    val holdFramesRemaining: Int
)

/**
 * Temporal filter v0.3:
 * - Separates raw detection from stabilized output and exposes tracking state.
 * - Uses motion-aware adaptive EMA + micro-jitter deadband for rock-solid corners.
 * - Rejects single-frame outlier jumps and requires consistent confirmation before switching regions.
 * - Holds the last valid quad briefly across transient misses (shorter hold during fast panning).
 */
class LiveQuadStabilizer(
    private val maxHoldFramesStatic: Int = 6,
    private val maxHoldFramesMoving: Int = 3,
    private val requiredSwitchFrames: Int = 3
) {
    private var lockedQuad: DocumentQuad? = null
    private var pendingCandidate: DocumentQuad? = null
    private var pendingHits: Int = 0
    private var missingFrames: Int = 0

    /** Convenience wrapper returning only the stabilized quad. */
    fun update(current: DocumentQuad?, motionScore: Float = 0f): DocumentQuad? =
        updateDetailed(current, motionScore).stabilizedQuad

    fun updateDetailed(current: DocumentQuad?, motionScore: Float = 0f): StabilizerOutput {
        val motion = motionScore.coerceIn(0f, 1f)
        val raw = current?.normalizedOrder()

        if (raw == null) {
            return handleMissingDetection(motion)
        }

        missingFrames = 0
        val currentLocked = lockedQuad

        // 1. Initial acquisition path when no quad is locked yet.
        if (currentLocked == null) {
            if (raw.confidence >= 0.64f) {
                lockedQuad = raw
                pendingCandidate = null
                pendingHits = 0
                return StabilizerOutput(raw, raw, TrackingState.LOCKED, motion, 0)
            }
            val pending = pendingCandidate
            if (pending != null && normalizedJump(pending, raw) <= 0.16f) {
                pendingHits++
                val blended = blendQuads(pending, raw, 0.5f)
                if (pendingHits >= 2) {
                    lockedQuad = blended
                    pendingCandidate = null
                    pendingHits = 0
                    return StabilizerOutput(raw, blended, TrackingState.LOCKED, motion, 0)
                }
                pendingCandidate = blended
                return StabilizerOutput(raw, blended, TrackingState.ACQUIRING, motion, 0)
            } else {
                pendingCandidate = raw
                pendingHits = 1
                return StabilizerOutput(raw, null, TrackingState.ACQUIRING, motion, 0)
            }
        }

        // 2. Active tracking path: check whether incoming detection matches locked region.
        val jump = normalizedJump(currentLocked, raw)
        val maxPlausibleJump = 0.18f + motion * 0.28f

        if (jump > maxPlausibleJump) {
            // Sudden jump to a distant region: treat as outlier until confirmed across frames.
            val pending = pendingCandidate
            if (pending != null && normalizedJump(pending, raw) <= 0.15f) {
                pendingHits++
                pendingCandidate = blendQuads(pending, raw, 0.5f)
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
                return StabilizerOutput(raw, accepted, TrackingState.LOCKED, motion, 0)
            }

            // Hold existing lock while ignoring unconfirmed outlier jump.
            return StabilizerOutput(raw, currentLocked, TrackingState.HOLDING, motion, 1)
        }

        // Consistent with locked quad: clear pending switch and compute adaptive blend factor.
        pendingCandidate = null
        pendingHits = 0

        val alpha = computeAdaptiveAlpha(
            jump = jump,
            motion = motion,
            confidence = raw.confidence
        )
        val stabilized = blendQuads(currentLocked, raw, alpha)
        lockedQuad = stabilized
        return StabilizerOutput(raw, stabilized, TrackingState.LOCKED, motion, 0)
    }

    private fun handleMissingDetection(motion: Float): StabilizerOutput {
        val currentLocked = lockedQuad
        pendingCandidate = null
        pendingHits = 0

        if (currentLocked == null) {
            missingFrames = 0
            return StabilizerOutput(null, null, TrackingState.SEARCHING, motion, 0)
        }

        missingFrames++
        val maxHold = if (motion > 0.45f) maxHoldFramesMoving else maxHoldFramesStatic
        if (missingFrames > maxHold) {
            lockedQuad = null
            missingFrames = 0
            return StabilizerOutput(null, null, TrackingState.SEARCHING, motion, 0)
        }

        val decayedConfidence = (currentLocked.confidence * 0.94f).coerceAtLeast(0.35f)
        val held = currentLocked.copy(confidence = decayedConfidence)
        lockedQuad = held
        return StabilizerOutput(
            rawQuad = null,
            stabilizedQuad = held,
            state = TrackingState.HOLDING,
            motionScore = motion,
            holdFramesRemaining = (maxHold - missingFrames).coerceAtLeast(0)
        )
    }

    private fun computeAdaptiveAlpha(jump: Float, motion: Float, confidence: Float): Float {
        // Micro-jitter deadband when camera is nearly stationary.
        if (motion < 0.14f && jump < 0.009f) {
            return 0.08f
        }
        val base = when {
            motion > 0.55f || jump > 0.10f -> 0.72f
            motion > 0.25f || jump > 0.045f -> 0.48f
            confidence < 0.55f -> 0.18f
            else -> 0.28f
        }
        val confWeight = (0.85f + 0.25f * confidence).coerceIn(0.8f, 1.1f)
        return (base * confWeight).coerceIn(0.08f, 0.85f)
    }

    private fun normalizedJump(a: DocumentQuad, b: DocumentQuad): Float {
        val diagA = hypot(a.tr.x - a.bl.x, a.tr.y - a.bl.y)
        val diagB = hypot(b.tr.x - b.bl.x, b.tr.y - b.bl.y)
        val scale = ((diagA + diagB) * 0.5f).coerceAtLeast(1f)
        return a.maxCornerDistance(b) / scale
    }

    private fun blendQuads(old: DocumentQuad, target: DocumentQuad, alpha: Float): DocumentQuad {
        fun mix(a: PointF2, b: PointF2) = PointF2(
            x = a.x + (b.x - a.x) * alpha,
            y = a.y + (b.y - a.y) * alpha
        )
        val blendedConfidence = old.confidence + (target.confidence - old.confidence) * 0.45f
        return DocumentQuad(
            tl = mix(old.tl, target.tl),
            tr = mix(old.tr, target.tr),
            br = mix(old.br, target.br),
            bl = mix(old.bl, target.bl),
            confidence = blendedConfidence.coerceIn(0f, 1f),
            sideScores = target.sideScores
        )
    }

    fun reset() {
        lockedQuad = null
        pendingCandidate = null
        pendingHits = 0
        missingFrames = 0
    }
}
