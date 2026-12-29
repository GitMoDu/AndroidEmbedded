package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision

import kotlin.math.hypot

/**
 * Shared tuning constants and internal geometry/state models used across the
 * [OpticalStripTracker] pipeline ([ModulationGridTracker], [StripGeometryFitter],
 * [StripAcquisitionEngine], and [LockedStripTracker]).
 */
internal object StripTrackerConfig {
    const val DEFAULT_SLOT_COUNT = 4
    const val MAX_SLOT_COUNT = 64
    val SUPPORTED_STRIP_COUNTS = intArrayOf(64, 32, 16, 8, 4, 2, 1)
    val AUTO_SEARCH_COUNTS = intArrayOf(64, 32, 16, 8, 4)
    val COALESCED_AUTO_COUNTS = intArrayOf(16, 8, 4, 2)
    const val MIN_FLASH_DIFF = 34f
    const val MIN_MOD_SPAN = 22f
    const val MOD_ENVELOPE_TAU_MS = 420f
    const val MOD_IDLE_RESET_NS = 300_000_000L
    const val HIGH_DIFF_FRESHNESS_NS = 650_000_000L
    const val LOCALIZED_FLICKER_RESET_NS = 700_000_000L
    const val MIN_FLICKER_EDGES_TO_LOCK = 3
    const val MIN_MANUAL_SINGLE_LANE_FLICKER_EDGES = 2
    const val WIDE_MODULATION_MAX_FRAC_DEFAULT = 0.38f
    const val WIDE_MODULATION_MAX_FRAC_MANUAL_SINGLE = 0.55f
    const val SLOT_BASELINE_TAU_MS = 250f
    const val MIN_LOCK_MOD_DELTA = 14f
    const val STATIC_LOCK_YIELD_TO_FLICKER_NS = 350_000_000L
    const val DEAD_SLOT_EVICT_NS = 450_000_000L
    const val STATIC_LOCK_IDLE_TIMEOUT_NS = 2_500_000_000L
    const val MIN_LOCK_SLOT_CONTRAST = 30f
    const val MIN_PEDESTAL_SLOT_CONTRAST = 20f
    const val MIN_PEDESTAL_TRACK_CONTRAST = 16f
    const val MIN_BLOOMED_BAR_DIFF = 42f
    const val DIFFUSED_BAR_VALLEY_THRESHOLD = 0.38f
    const val MIN_UNIFORMITY_RATIO = 0.38f
    const val MAX_CANDIDATE_PEAKS = 80
    const val MAX_PERSPECTIVE_C = 0.42f
    const val SCALE_DEADBAND = 0.022f
    const val LOCK_DARK_TIMEOUT_NS = 1_400_000_000L
    const val SINGLE_LANE_LOCK_DARK_TIMEOUT_NS = 2_500_000_000L
    const val MANUAL_SINGLE_LANE_LOCK_DARK_TIMEOUT_NS = 4_500_000_000L
    const val BLACK_OFF_PEDESTAL_SUPPRESS_NS = 1_500_000_000L
    const val EXPECTED_LANE_HINT_TTL_NS = 15_000_000_000L
    val VALLEY_PROBE_FRACS = floatArrayOf(0.38f, 0.41f, 0.44f, 0.47f, 0.50f, 0.53f, 0.56f, 0.59f, 0.62f)
}

internal data class Peak(
    val x: Float,
    val y: Float,
    val diff: Float,
)

internal data class CoalescedChain(
    val peaks: List<Pair<Float, Peak>>,
    val counts: List<Int>,
)

internal data class CentroidMeasurement(
    val cx: Float,
    val cy: Float,
    val contrast: Float,
)

internal data class ProjectiveFit1D(
    val p0: Float,
    val p1: Float,
    val c: Float,
    val rmsError: Float,
)

internal data class FlashDiffSummary(
    val maxDiff: Float,
    val brightPixelCount: Int,
    val negDiffPixelCount: Int,
)

internal class StripModel(
    val slotCount: Int,
    var centerX: Float,
    var centerY: Float,
    var dirX: Float,
    var dirY: Float,
    var halfLengthPx: Float, // p1 in u(s) = (p0 + p1*s)/(1 + c*s), s in [-1, 1]
    val anchorHalfLengthPx: Float,
    var perspectiveC: Float, // clamped to [-0.42, 0.42]
    var pitchPx: Float,
    var peakContrast: Float,
    var lastLitTimestampNs: Long,
    var hasPedestal: Boolean = false,
    var pedestalContrast: Float = 0f,
    var lastDarkOffTimestampNs: Long = 0L,
    var consecutivePartialDiscoveryFrames: Int = 0,
    var lastModulatedTimestampNs: Long = lastLitTimestampNs,
    var lastSlotEnvTimestampNs: Long = lastLitTimestampNs,
    var slotBaselineInitialized: Boolean = false,
    var isDiffusedBar: Boolean = false,
    var interSlotValleyRatio: Float = 0f,
    val slotX: FloatArray = FloatArray(slotCount),
    val slotY: FloatArray = FloatArray(slotCount),
    val slotPcbBg: FloatArray = FloatArray(slotCount),
    val slotBaseline: FloatArray = FloatArray(slotCount),
    val slotBaselineR: FloatArray = FloatArray(slotCount),
    val slotBaselineG: FloatArray = FloatArray(slotCount),
    val slotBaselineB: FloatArray = FloatArray(slotCount),
    val slotLastModulatedNs: LongArray = LongArray(slotCount) { lastLitTimestampNs },
    val slotLit: BooleanArray = BooleanArray(slotCount),
) {
    val lastSlot: Int get() = slotCount - 1
    val pitchSpans: Float get() = if (slotCount <= 1) 1f else (slotCount - 1).toFloat()

    fun recomputeSlotCoords() {
        if (slotCount <= 1) {
            slotX[0] = centerX
            slotY[0] = centerY
            return
        }
        val c = if (slotCount <= 2) 0f else perspectiveC.coerceIn(
            -StripTrackerConfig.MAX_PERSPECTIVE_C,
            StripTrackerConfig.MAX_PERSPECTIVE_C,
        )
        for (i in 0 until slotCount) {
            val s = (2 * i - lastSlot) / pitchSpans
            val u = (halfLengthPx * s) / (1f + c * s)
            slotX[i] = centerX + dirX * u
            slotY[i] = centerY + dirY * u
        }
        pitchPx = ((hypot(
            (slotX[lastSlot] - slotX[0]).toDouble(),
            (slotY[lastSlot] - slotY[0]).toDouble(),
        ).toFloat()) / pitchSpans).coerceAtLeast(3f)
    }
}
