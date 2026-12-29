package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision

import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.DEAD_SLOT_EVICT_NS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.DIFFUSED_BAR_VALLEY_THRESHOLD
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.EXPECTED_LANE_HINT_TTL_NS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MANUAL_SINGLE_LANE_LOCK_DARK_TIMEOUT_NS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_FLICKER_EDGES_TO_LOCK
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_MANUAL_SINGLE_LANE_FLICKER_EDGES
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.SINGLE_LANE_LOCK_DARK_TIMEOUT_NS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.STATIC_LOCK_IDLE_TIMEOUT_NS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.STATIC_LOCK_YIELD_TO_FLICKER_NS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.SUPPORTED_STRIP_COUNTS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.WIDE_MODULATION_MAX_FRAC_DEFAULT
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.WIDE_MODULATION_MAX_FRAC_MANUAL_SINGLE
import kotlin.math.max

/**
 * Real-time flicker-first optical strip/lamp detector and handheld stabilizer/tracker for
 * Discovery v5 profiles (`1, 2, 4, 8, 16, 32, 64` lanes).
 *
 * Lifecycle:
 * 1. **SEARCHING (Flicker-first acquisition):**
 *    [ModulationGridTracker] downsamples the upright Y-plane to ~160x120 and maintains both a
 *    slow background EMA (`diff = Y - bg`) and a per-cell decaying modulation envelope
 *    (`modMax - modMin`) so static room lights, windows, monitors, and white strip PCBs cancel
 *    out completely. [StripAcquisitionEngine] acquires ONLY on temporal modulation:
 *    - `N` collinear flashing peaks fitted via [StripGeometryFitter] with a closed-form **1D
 *      projective foreshortening model** `u(s) = (p0 + p1 * s) / (1 + c * s)`, OR
 *    - coalesced 2-LED pairs (e.g. `BlobLeds = 2, GapLeds = 1`), OR
 *    - an elongated flashing bar fallback if adjacent `GapLeds = 0` LEDs slightly bloom together, OR
 *    - any localized in-phase flickering source (1-LED bulb, 2-LED strip, 15-LED monochrome strip)
 *      once a genuine `HIGH <-> LOW` flicker cycle is observed.
 * 2. **LOCKED (Modulation-gated 60 fps visual tracking):**
 *    [LockedStripTracker] re-anchors visually via damped 2D similarity / translation updates while
 *    gating local centroiding and shift recovery against the live temporal modulation grid so
 *    nearby static high-brightness objects cannot pull or hijack the lock. Non-modulating static
 *    locks promptly yield to active flickers elsewhere (350 ms) or release after idle timeout (2.5 s).
 */
class OpticalStripTracker : BlobDetector {

    private val gridTracker = ModulationGridTracker()
    private val acquisitionEngine = StripAcquisitionEngine(gridTracker)
    private val lockedTracker = LockedStripTracker(gridTracker)

    private var discoveryListening = true

    // Optional user-selected fixed lane count (1, 2, 4, 8, 16, 32, or 64). Persists across reset().
    private var manualLaneCount: Int? = null

    // Optional target lane count supplied by discovery descriptor (1, 2, 4, 8, 16, 32, or 64).
    private var expectedLaneCount: Int? = null
    private var expectedLaneCountUpdatedAtNs: Long = 0L

    // Active locked 1D strip model (null while searching).
    private var lockedModel: StripModel? = null

    private val effectiveExpectedLaneCount: Int?
        get() = manualLaneCount ?: expectedLaneCount

    private val isManualSingleLane: Boolean
        get() = manualLaneCount == 1

    val isLocked: Boolean
        get() = lockedModel != null

    override val globalDiscoveryBrightness: Float?
        get() = gridTracker.lastGlobalDiscoveryBrightness

    override fun setDiscoveryListening(active: Boolean) {
        discoveryListening = active
    }

    override fun setManualLaneCount(laneCount: Int?) {
        val normalized = laneCount?.takeIf { it in SUPPORTED_STRIP_COUNTS }
        if (normalized == manualLaneCount) return
        manualLaneCount = normalized
        val current = lockedModel
        if (normalized != null && current != null) {
            val compatible = if (normalized == 1) {
                current.slotCount == 1
            } else {
                current.slotCount >= normalized && (current.slotCount % normalized == 0)
            }
            if (!compatible) {
                lockedModel = null
                gridTracker.resetBackground()
            }
        }
    }

    override fun setExpectedLaneCount(laneCount: Int?) {
        val normalized = laneCount?.takeIf { it in SUPPORTED_STRIP_COUNTS }
        if (normalized == null) {
            expectedLaneCountUpdatedAtNs = 0L
        }
        if (normalized == expectedLaneCount) return
        expectedLaneCount = normalized
        val target = effectiveExpectedLaneCount
        val current = lockedModel
        if (target != null && current != null) {
            val compatiblePhysicalMultiple = if (target == 1 && manualLaneCount == 1) {
                current.slotCount == 1
            } else {
                current.slotCount >= target && (current.slotCount % target == 0)
            }
            if (!compatiblePhysicalMultiple) {
                lockedModel = null
                gridTracker.resetBackground()
            }
        }
    }

    override fun onDiscoveryValidated(laneCount: Int, frame: LuminanceFrame): BlobDetectionResult? {
        val normalized = laneCount.takeIf { it in SUPPORTED_STRIP_COUNTS } ?: return null
        expectedLaneCount = normalized
        expectedLaneCountUpdatedAtNs = frame.timestampNs
        val targetLaneCount = manualLaneCount ?: normalized

        if (targetLaneCount == 1) {
            // 1-lane monochrome: collapse any provisional multi-LED lock (e.g. 8 of 15 LEDs) OR
            // unlocked single-LED/bulb lamp into a true 1-slot lock wrapping ALL modulating pixels.
            val singleModel = acquisitionEngine.buildSingleLaneModelFromDiscovery(frame)
            if (singleModel != null) {
                lockedModel = singleModel
                return lockedTracker.buildLockedResult(frame, singleModel, effectiveExpectedLaneCount, isManualSingleLane)
            }
            val current = lockedModel
            return if (current != null) {
                lockedTracker.buildLockedResult(frame, current, effectiveExpectedLaneCount, isManualSingleLane)
            } else {
                null
            }
        }

        // Multi-lane (2, 4, 8, 16, 32, 64): keep existing lock if its slot count is an exact
        // compatible multiple (M = k * N) AND its slots are actively modulating in the discovery
        // map; otherwise immediately build an exact N-lane lock from the fresh discovery HIGH map.
        val current = lockedModel
        if (current != null && current.slotCount >= targetLaneCount && (current.slotCount % targetLaneCount == 0)) {
            if (!gridTracker.hasFreshHighDiff(frame.timestampNs) || gridTracker.isModelModulatingInDiscovery(current)) {
                return lockedTracker.buildLockedResult(frame, current, effectiveExpectedLaneCount, isManualSingleLane)
            }
        }

        val multiModel = acquisitionEngine.buildMultiLaneModelFromDiscovery(targetLaneCount, frame)
        if (multiModel != null) {
            if (gridTracker.hasFreshHighDiff(frame.timestampNs)) {
                val valley = gridTracker.measureGridInterSlotValleyRatio(multiModel, gridTracker.lastHighDiffGrid)
                if (valley > multiModel.interSlotValleyRatio) {
                    multiModel.interSlotValleyRatio = valley
                }
                if (valley > DIFFUSED_BAR_VALLEY_THRESHOLD) {
                    multiModel.isDiffusedBar = true
                }
            }
            lockedModel = multiModel
            return lockedTracker.buildLockedResult(frame, multiModel, effectiveExpectedLaneCount, isManualSingleLane)
        }

        // If we had an incompatible or non-modulating lock and couldn't build a replacement yet,
        // drop the stale lock so searchForStrip can acquire the validated lane count cleanly.
        val misalignedCurrent = current != null &&
            gridTracker.hasFreshHighDiff(frame.timestampNs) &&
            !gridTracker.isModelModulatingInDiscovery(current)
        if (current != null && (current.slotCount < targetLaneCount || current.slotCount % targetLaneCount != 0 || misalignedCurrent)) {
            lockedModel = null
            gridTracker.resetBackground()
        }
        return lockedModel?.let { lockedTracker.buildLockedResult(frame, it, effectiveExpectedLaneCount, isManualSingleLane) }
    }

    override fun detect(frame: LuminanceFrame): BlobDetectionResult {
        if (frame.uprightWidth < 32 || frame.uprightHeight < 32) {
            return BlobDetectionResult.NotDetected
        }

        val manualMono = isManualSingleLane
        // Keep the lightweight (~160x120) per-cell modulation grid live on every frame so locked
        // tracking always distinguishes true flickering sources from nearby static high brightnesses.
        gridTracker.updateModulationGrid(
            frame = frame,
            wideModulationMaxFraction = if (manualMono) {
                WIDE_MODULATION_MAX_FRAC_MANUAL_SINGLE
            } else {
                WIDE_MODULATION_MAX_FRAC_DEFAULT
            },
        )

        val current = lockedModel
        if (current != null) {
            val stillValid = lockedTracker.trackLockedStrip(
                frame = frame,
                model = current,
                discoveryListening = discoveryListening,
                manualSingleLane = manualMono,
            )
            if (stillValid) {
                if (discoveryListening) {
                    val staticDurationNs = frame.timestampNs - current.lastModulatedTimestampNs
                    val minFlickerEdges = if (manualMono) {
                        MIN_MANUAL_SINGLE_LANE_FLICKER_EDGES
                    } else {
                        MIN_FLICKER_EDGES_TO_LOCK
                    }
                    val activeFlickerElsewhere =
                        staticDurationNs >= STATIC_LOCK_YIELD_TO_FLICKER_NS &&
                            gridTracker.localizedFlickerEdges >= minFlickerEdges &&
                            gridTracker.hasFreshHighDiff(frame.timestampNs) &&
                            !gridTracker.isModelModulatingInDiscovery(current)
                    var deadSlots = 0
                    if (current.slotCount >= 2) {
                        for (i in 0 until current.slotCount) {
                            if (frame.timestampNs - current.slotLastModulatedNs[i] >= DEAD_SLOT_EVICT_NS) {
                                deadSlots++
                            }
                        }
                    }
                    val allowedDeadSlots = if (current.slotCount <= 4) 0 else max(1, current.slotCount / 8)
                    val hasDeadSlotWhileActive = current.slotCount >= 2 &&
                        deadSlots > allowedDeadSlots &&
                        (staticDurationNs < DEAD_SLOT_EVICT_NS ||
                            (gridTracker.hasFreshHighDiff(frame.timestampNs) && !gridTracker.isModelModulatingInDiscovery(current)))
                    // When a 1-lane lamp is dark (OFF), allow the extended 1-lane dark hold
                    // window before evicting so pauses between bursts don't drop tracking;
                    // lamps stuck solid ON still expire after STATIC_LOCK_IDLE_TIMEOUT_NS.
                    val idleTimeoutNs = if (current.slotCount == 1 && !current.slotLit[0]) {
                        if (manualMono) MANUAL_SINGLE_LANE_LOCK_DARK_TIMEOUT_NS else SINGLE_LANE_LOCK_DARK_TIMEOUT_NS
                    } else {
                        STATIC_LOCK_IDLE_TIMEOUT_NS
                    }
                    val idleStaticExpired = staticDurationNs >= idleTimeoutNs
                    if (activeFlickerElsewhere || hasDeadSlotWhileActive || idleStaticExpired) {
                        lockedModel = null
                        if (activeFlickerElsewhere) {
                            expectedLaneCount = null
                            expectedLaneCountUpdatedAtNs = 0L
                        }
                        gridTracker.resetBackground()
                    } else {
                        if (expectedLaneCount != null) {
                            expectedLaneCountUpdatedAtNs = frame.timestampNs
                        }
                        return lockedTracker.buildLockedResult(frame, current, effectiveExpectedLaneCount, manualMono)
                    }
                } else {
                    if (expectedLaneCount != null) {
                        expectedLaneCountUpdatedAtNs = frame.timestampNs
                    }
                    return lockedTracker.buildLockedResult(frame, current, effectiveExpectedLaneCount, manualMono)
                }
            } else {
                // Lost lock (e.g., strip moved off-screen or dark > timeout) -> return to searching
                lockedModel = null
                gridTracker.resetBackground()
            }
        }

        // Expire stale auto-learned expectedLaneCount hints after prolonged unlocked idle so
        // switching to a different lamp later does not stay constrained to an old lane count.
        if (manualLaneCount == null &&
            expectedLaneCount != null &&
            expectedLaneCountUpdatedAtNs > 0L &&
            frame.timestampNs > expectedLaneCountUpdatedAtNs &&
            (frame.timestampNs - expectedLaneCountUpdatedAtNs) >= EXPECTED_LANE_HINT_TTL_NS
        ) {
            expectedLaneCount = null
            expectedLaneCountUpdatedAtNs = 0L
        }

        // SEARCHING mode: acquire ONLY on temporal modulation / flickers (never static brightness).
        val acquired = acquisitionEngine.searchForStrip(
            frame = frame,
            expectedLaneCount = effectiveExpectedLaneCount,
            manualSingleLane = manualMono,
        )
        if (acquired != null) {
            lockedModel = acquired
            if (expectedLaneCount != null) {
                expectedLaneCountUpdatedAtNs = frame.timestampNs
            }
            return lockedTracker.buildLockedResult(frame, acquired, effectiveExpectedLaneCount, manualMono)
        }

        return BlobDetectionResult.NotDetected
    }

    override fun reset() {
        lockedModel = null
        expectedLaneCount = null
        expectedLaneCountUpdatedAtNs = 0L
        gridTracker.reset()
        discoveryListening = true
    }
}
