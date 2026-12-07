package dev.xperia.aidock.ui

/**
 * Shrink rule for spend figures (`$1,222.97`): they never wrap. A figure keeps
 * its base size while it fits its column; when it is too wide the size scales
 * down, but never below [MIN_RATIO] of the base size. No ellipsis.
 */
object SpendFit {
    const val MIN_RATIO = 0.6f

    /**
     * Text size (same unit as [baseSize]) that fits [textWidthAtBase] into
     * [available]. [textWidthAtBase] is the text measured at [baseSize].
     */
    fun fittedSize(
        baseSize: Float,
        textWidthAtBase: Float,
        available: Float,
        minRatio: Float = MIN_RATIO,
    ): Float {
        if (textWidthAtBase <= 0f || available >= textWidthAtBase) return baseSize
        val ratio = (available / textWidthAtBase).coerceIn(minRatio, 1f)
        return baseSize * ratio
    }
}
