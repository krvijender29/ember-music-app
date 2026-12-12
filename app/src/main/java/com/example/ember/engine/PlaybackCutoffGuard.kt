package com.example.ember.engine

/**
 * Guards against ExoPlayer prematurely reporting STATE_ENDED when an HTTP/CDN stream cuts off
 * significantly before the track's known canonical duration.
 */
object PlaybackCutoffGuard {

    private const val MIN_GUARDABLE_DURATION_MS = 20_000L
    private const val MAX_ALLOWED_SHORTFALL_MS = 8_000L
    private const val PROGRESS_RATIO_THRESHOLD = 0.88

    data class PrematureEndCheck(
        val isPremature: Boolean,
        val resumePositionMs: Long,
        val canonicalDurationMs: Long
    )

    fun evaluatePrematureEnd(
        positionMs: Long,
        reportedDurationMs: Long,
        canonicalDurationMs: Long
    ): PrematureEndCheck {
        val expectedDuration = maxOf(canonicalDurationMs, reportedDurationMs)
        if (expectedDuration < MIN_GUARDABLE_DURATION_MS || positionMs <= 0L) {
            return PrematureEndCheck(false, positionMs, expectedDuration)
        }
        val remaining = expectedDuration - positionMs
        val progress = positionMs.toDouble() / expectedDuration.toDouble()
        val premature = remaining > MAX_ALLOWED_SHORTFALL_MS && progress < PROGRESS_RATIO_THRESHOLD
        return PrematureEndCheck(premature, positionMs.coerceAtLeast(0L), expectedDuration)
    }
}
