package com.example.nailnutri.analysis

/**
 * D1: On-device Personalization Calibrator.
 *
 * Adjusts classification confidence thresholds dynamically based on user feedback.
 * Supports optional condition-scoped offsets and feedback reasons while keeping
 * full backward compatibility with the global thresholdOffset API.
 */
object PersonalizationCalibrator {

    enum class FeedbackReason {
        ACCURATE,
        FALSE_POSITIVE,
        FALSE_NEGATIVE,
        WRONG_CONDITION
    }

    private const val MIN_OFFSET = -0.05f
    private const val MAX_OFFSET = 0.10f
    private const val STEP_INACCURATE = 0.02f
    private const val STEP_ACCURATE = -0.005f

    private val safetyProtectedConditions = setOf(
        "acral_melanoma",
        "acral_lentiginous_melanoma",
        "melanoma"
    )

    private val conditionOffsets = mutableMapOf<String, Float>()

    internal fun isSafetyProtected(condition: String): Boolean {
        val key = condition.trim().lowercase()
        return key in safetyProtectedConditions || key.contains("melanoma") || key.contains("acral")
    }

    @Volatile
    var thresholdOffset: Float = 0.0f
        private set

    @Volatile
    var totalFeedbackCount: Int = 0
        private set

    @Volatile
    var positiveFeedbackCount: Int = 0
        private set

    fun loadState(totalCount: Int, positiveCount: Int, savedOffset: Float) {
        totalFeedbackCount = totalCount.coerceAtLeast(0)
        positiveFeedbackCount = positiveCount.coerceIn(0, totalFeedbackCount)
        thresholdOffset = savedOffset.coerceIn(MIN_OFFSET, MAX_OFFSET)
    }

    @Synchronized
    fun loadConditionOffsets(offsets: Map<String, Float>) {
        conditionOffsets.clear()
        for ((rawKey, value) in offsets) {
            val key = rawKey.trim().lowercase()
            if (key.isEmpty() || isSafetyProtected(key) || !value.isFinite()) continue
            conditionOffsets[key] = value.coerceIn(MIN_OFFSET, MAX_OFFSET)
        }
    }

    @Synchronized
    fun exportConditionOffsets(): Map<String, Float> = conditionOffsets.toMap()

    fun recordFeedback(isAccurate: Boolean): Float {
        totalFeedbackCount++
        if (isAccurate) {
            positiveFeedbackCount++
            thresholdOffset = (thresholdOffset + STEP_ACCURATE).coerceIn(MIN_OFFSET, MAX_OFFSET)
        } else {
            thresholdOffset = (thresholdOffset + STEP_INACCURATE).coerceIn(MIN_OFFSET, MAX_OFFSET)
        }
        return thresholdOffset
    }

    /**
     * Condition-scoped feedback that avoids indiscriminately penalizing unrelated classes.
     * Safety-critical classes (e.g., acral melanoma) are strictly immune to threshold increases.
     */
    @Synchronized
    fun recordConditionFeedback(condition: String, reason: FeedbackReason): Float {
        totalFeedbackCount++
        val key = condition.trim().lowercase()
        if (isSafetyProtected(key)) {
            if (reason == FeedbackReason.ACCURATE) {
                positiveFeedbackCount++
            }
            return 0.0f
        }
        val current = conditionOffsets[key] ?: 0.0f
        val delta = when (reason) {
            FeedbackReason.ACCURATE -> {
                positiveFeedbackCount++
                STEP_ACCURATE
            }
            FeedbackReason.FALSE_POSITIVE -> STEP_INACCURATE
            FeedbackReason.FALSE_NEGATIVE -> -STEP_INACCURATE
            FeedbackReason.WRONG_CONDITION -> STEP_INACCURATE * 0.5f
        }
        val updated = (current + delta).coerceIn(MIN_OFFSET, MAX_OFFSET)
        conditionOffsets[key] = updated
        return updated
    }

    @Synchronized
    fun effectiveOffsetFor(condition: String): Float {
        val key = condition.trim().lowercase()
        // Never allow user feedback to raise the alert threshold for safety-critical lesions
        if (isSafetyProtected(key)) return 0.0f
        val scoped = conditionOffsets[key] ?: 0.0f
        return (thresholdOffset + scoped).coerceIn(MIN_OFFSET, MAX_OFFSET)
    }

    @Synchronized
    fun reset() {
        totalFeedbackCount = 0
        positiveFeedbackCount = 0
        thresholdOffset = 0.0f
        conditionOffsets.clear()
    }
}
