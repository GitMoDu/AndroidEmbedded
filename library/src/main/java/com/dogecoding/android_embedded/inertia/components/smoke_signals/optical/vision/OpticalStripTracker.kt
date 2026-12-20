package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision

import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.DEAD_SLOT_EVICT_NS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.DIFFUSED_BAR_VALLEY_THRESHOLD
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_FLICKER_EDGES_TO_LOCK
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.STATIC_LOCK_IDLE_TIMEOUT_NS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.STATIC_LOCK_YIELD_TO_FLICKER_NS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.SUPPORTED_STRIP_COUNTS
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

    // Optional target lane count supplied by v5 discovery descriptor (1, 2, 4, 8, 16, 32, or 64).
    private var expectedLaneCount: Int? = null

    // Active locked 1D strip model (null while searching).
    private var lockedModel: StripModel? = null

    val isLocked: Boolean
        get() = lockedModel != null

    override val globalDiscoveryBrightness: Float?
        get() = gridTracker.lastGlobalDiscoveryBrightness

    override fun setDiscoveryListening(active: Boolean) {
        discoveryListening = active
    }

    override fun setExpectedLaneCount(laneCount: Int?) {
        val normalized = laneCount?.takeIf { it in SUPPORTED_STRIP_COUNTS }
        if (normalized == expectedLaneCount) return
        expectedLaneCount = normalized
        val current = lockedModel
        if (normalized != null && current != null) {
            val compatiblePhysicalMultiple = current.slotCount >= normalized &&
                (current.slotCount % normalized == 0)
            if (!compatiblePhysicalMultiple) {
                lockedModel = null
                gridTracker.resetBackground()
            }
        }
    }

    override fun onDiscoveryValidated(laneCount: Int, frame: LuminanceFrame): BlobDetectionResult? {
        val normalized = laneCount.takeIf { it in SUPPORTED_STRIP_COUNTS } ?: return null
        expectedLaneCount = normalized

        if (normalized == 1) {
            // 1-lane monochrome: collapse any provisional multi-LED lock (e.g. 8 of 15 LEDs) OR
            // unlocked single-LED/bulb lamp into a true 1-slot lock wrapping ALL modulating pixels.
            val singleModel = acquisitionEngine.buildSingleLaneModelFromDiscovery(frame)
            if (singleModel != null) {
                lockedModel = singleModel
                return lockedTracker.buildLockedResult(frame, singleModel, expectedLaneCount)
            }
            val current = lockedModel
            return if (current != null) {
                lockedTracker.buildLockedResult(frame, current, expectedLaneCount)
            } else {
                null
            }
        }

        // Multi-lane (2, 4, 8, 16, 32, 64): keep existing lock if its slot count is an exact
        // compatible multiple (M = k * N) AND its slots are actively modulating in the discovery
        // map; otherwise immediately build an exact N-lane lock from the fresh discovery HIGH map.
        val current = lockedModel
        if (current != null && current.slotCount >= normalized && (current.slotCount % normalized == 0)) {
            if (!gridTracker.hasFreshHighDiff(frame.timestampNs) || gridTracker.isModelModulatingInDiscovery(current)) {
                return lockedTracker.buildLockedResult(frame, current, expectedLaneCount)
            }
        }

        val multiModel = acquisitionEngine.buildMultiLaneModelFromDiscovery(normalized, frame)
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
            return lockedTracker.buildLockedResult(frame, multiModel, expectedLaneCount)
        }

        // If we had an incompatible or non-modulating lock and couldn't build a replacement yet,
        // drop the stale lock so searchForStrip can acquire the validated lane count cleanly.
        val misalignedCurrent = current != null &&
            gridTracker.hasFreshHighDiff(frame.timestampNs) &&
            !gridTracker.isModelModulatingInDiscovery(current)
        if (current != null && (current.slotCount < normalized || current.slotCount % normalized != 0 || misalignedCurrent)) {
            lockedModel = null
            gridTracker.resetBackground()
        }
        return lockedModel?.let { lockedTracker.buildLockedResult(frame, it, expectedLaneCount) }
    }

    override fun detect(frame: LuminanceFrame): BlobDetectionResult {
        if (frame.uprightWidth < 32 || frame.uprightHeight < 32) {
            return BlobDetectionResult.NotDetected
        }

        // Keep the lightweight (~160x120) per-cell modulation grid live on every frame so locked
        // tracking always distinguishes true flickering sources from nearby static high brightnesses.
        gridTracker.updateModulationGrid(frame)

        val current = lockedModel
        if (current != null) {
            val stillValid = lockedTracker.trackLockedStrip(frame, current, discoveryListening)
            if (stillValid) {
                if (discoveryListening) {
                    val staticDurationNs = frame.timestampNs - current.lastModulatedTimestampNs
                    val activeFlickerElsewhere =
                        staticDurationNs >= STATIC_LOCK_YIELD_TO_FLICKER_NS &&
                            gridTracker.localizedFlickerEdges >= MIN_FLICKER_EDGES_TO_LOCK &&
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
                    val idleStaticExpired = staticDurationNs >= STATIC_LOCK_IDLE_TIMEOUT_NS
                    if (activeFlickerElsewhere || hasDeadSlotWhileActive || idleStaticExpired) {
                        lockedModel = null
                        if (activeFlickerElsewhere) {
                            expectedLaneCount = null
                        }
                        gridTracker.resetBackground()
                    } else {
                        return lockedTracker.buildLockedResult(frame, current, expectedLaneCount)
                    }
                } else {
                    return lockedTracker.buildLockedResult(frame, current, expectedLaneCount)
                }
            } else {
                // Lost lock (e.g., strip moved off-screen or dark > 1.4s) -> return to searching
                lockedModel = null
                gridTracker.resetBackground()
            }
        }

        // SEARCHING mode: acquire ONLY on temporal modulation / flickers (never static brightness).
        val acquired = acquisitionEngine.searchForStrip(frame, expectedLaneCount)
        if (acquired != null) {
            lockedModel = acquired
            return lockedTracker.buildLockedResult(frame, acquired, expectedLaneCount)
        }

        return BlobDetectionResult.NotDetected
    }

    override fun reset() {
        lockedModel = null
        expectedLaneCount = null
        gridTracker.reset()
        discoveryListening = true
    }
}
