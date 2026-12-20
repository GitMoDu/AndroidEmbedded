package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobDetectionResult
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobDetector
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobRegion
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobSampler
import java.util.Locale

/**
 * Manages strip-lock lifecycle transitions (acquired / target-switched / lost), locked-aggregate
 * flatness monitoring, global-vs-locked discovery brightness source selection, and handover
 * locked-low baseline averaging.
 */
internal class StripLockStateTracker {
    var wasTrackerLocked: Boolean = false
        private set
    var lockedStripProfile: OpticalProfile? = null
    var discoveryUsingGlobalSource: Boolean = false
    var recalibrateLockedAtPayloadStart: Boolean = false

    private var lastLockedRegions: List<BlobRegion>? = null
    private var lastLockedAngleDeg: Float = Float.NaN
    private var lastLockedPitchPx: Float = 0f
    private var lockedFramesCount: Int = 0
    private var lockedAggMin: Float = 1f
    private var lockedAggMax: Float = 0f
    private var handoverLockedLowSum: Float = 0f
    private var handoverLockedLowCount: Int = 0

    fun resetLockState() {
        wasTrackerLocked = false
        lastLockedRegions = null
        lastLockedAngleDeg = Float.NaN
        lastLockedPitchPx = 0f
        resetLockedAggregateMonitor()
    }

    fun resetDiscoverySourceState(clearLockedProfile: Boolean) {
        discoveryUsingGlobalSource = false
        handoverLockedLowSum = 0f
        handoverLockedLowCount = 0
        if (clearLockedProfile) {
            lockedStripProfile = null
        }
    }

    fun onDiscoveryFailed(blobDetector: BlobDetector) {
        discoveryUsingGlobalSource = false
        handoverLockedLowSum = 0f
        handoverLockedLowCount = 0
        recalibrateLockedAtPayloadStart = false
        if (!wasTrackerLocked) {
            lockedStripProfile = null
            blobDetector.setExpectedLaneCount(null)
        }
    }

    fun onDescriptorValidatedBegin(profile: OpticalProfile) {
        lockedStripProfile = profile
        handoverLockedLowSum = 0f
        handoverLockedLowCount = 0
        recalibrateLockedAtPayloadStart = false
    }

    /**
     * Records tracker lock state after `onDiscoveryValidated` returns a [reLocked] strip.
     * Returns `true` when the locked region geometry changed relative to [prevLocked].
     */
    fun applyDescriptorRelock(
        prevLocked: BlobDetectionResult.Locked?,
        reLocked: BlobDetectionResult.Locked,
    ): Boolean {
        val regionsChanged = prevLocked == null ||
            !regionsApproximatelyEqual(prevLocked.regions, reLocked.regions)
        wasTrackerLocked = true
        lastLockedRegions = reLocked.regions
        lastLockedAngleDeg = reLocked.cutoutQuad.angleDegrees
        lastLockedPitchPx = reLocked.pitchUprightPx
        if (regionsChanged) {
            recalibrateLockedAtPayloadStart = true
            resetLockedAggregateMonitor()
        }
        return regionsChanged
    }

    fun recordHandoverLockedLow(lockedAggregateBrightness: Float) {
        handoverLockedLowSum += lockedAggregateBrightness
        handoverLockedLowCount++
    }

    fun handoverLockedLowMeanOr(fallback: Float): Float =
        if (handoverLockedLowCount > 0) handoverLockedLowSum / handoverLockedLowCount else fallback

    fun resetLockedAggregateMonitor() {
        lockedFramesCount = 0
        lockedAggMin = 1f
        lockedAggMax = 0f
    }

    fun reconcileLockTransition(
        locked: BlobDetectionResult.Locked?,
        discoveryDecoder: FourBFiveBDecoder,
        blobDetector: BlobDetector,
        blobSampler: BlobSampler,
        onResetDiscoveryLaneCalibration: () -> Unit,
        onParallelTrackingLost: (detail: String) -> Unit,
        onSeekTrackingLost: (detail: String) -> Unit,
        onLifecycleLog: (String) -> Unit,
    ) {
        if (locked != null && !wasTrackerLocked) {
            wasTrackerLocked = true
            lastLockedRegions = locked.regions
            lastLockedAngleDeg = locked.cutoutQuad.angleDegrees
            lastLockedPitchPx = locked.pitchUprightPx
            resetLockedAggregateMonitor()
            // Clear stale ROI calibration inherited from unaligned manual reticles, but NEVER
            // reset discoveryDecoder here so an active discovery burst (or Edge 0) is never dropped.
            blobSampler.reset()
            onResetDiscoveryLaneCalibration()
            onLifecycleLog(
                String.format(
                    Locale.US,
                    "TRACK LOCKED slots=%d angle=%.1f° pitch=%.1fpx c=%.2f lit=%d",
                    locked.regions.size,
                    locked.cutoutQuad.angleDegrees,
                    locked.pitchUprightPx,
                    locked.perspectiveC,
                    locked.litSlotCount,
                ),
            )
        } else if (locked != null) {
            val prevRegions = lastLockedRegions
            val prevAngle = lastLockedAngleDeg
            val prevPitch = lastLockedPitchPx
            lastLockedRegions = locked.regions
            lastLockedAngleDeg = locked.cutoutQuad.angleDegrees
            lastLockedPitchPx = locked.pitchUprightPx
            if (prevRegions != null && isLockedTargetSwitched(
                    prev = prevRegions,
                    next = locked.regions,
                    prevAngleDeg = prevAngle,
                    nextAngleDeg = locked.cutoutQuad.angleDegrees,
                    prevPitchPx = prevPitch,
                    nextPitchPx = locked.pitchUprightPx,
                )
            ) {
                resetLockedAggregateMonitor()
                blobSampler.reset()
                onResetDiscoveryLaneCalibration()
                if (discoveryDecoder.stage == DiscoveryStage.SEEK_DISCOVERY) {
                    lockedStripProfile = null
                }
                onLifecycleLog(
                    String.format(
                        Locale.US,
                        "TRACK SWITCHED slots=%d angle=%.1f° pitch=%.1fpx",
                        locked.regions.size,
                        locked.cutoutQuad.angleDegrees,
                        locked.pitchUprightPx,
                    ),
                )
            }
        } else if (wasTrackerLocked) {
            resetLockState()
            when (val stage = discoveryDecoder.stage) {
                DiscoveryStage.PAYLOAD_PARALLEL -> {
                    val lostDetail = "Strip lost mid-transmission (${stage.label}) — reacquiring discovery"
                    onParallelTrackingLost(lostDetail)
                    onLifecycleLog("TRACK RELEASED -> SEEK_DISCOVERY ($lostDetail)")
                }
                DiscoveryStage.SEEK_DISCOVERY -> {
                    lockedStripProfile = null
                    blobDetector.setExpectedLaneCount(null)
                    val lostDetail = "Strip lock dropped — listening for next discovery burst"
                    onSeekTrackingLost(lostDetail)
                    onLifecycleLog("TRACK RELEASED -> SEEK_DISCOVERY ($lostDetail)")
                }
                DiscoveryStage.TRAINING,
                DiscoveryStage.READING_DESCRIPTOR,
                DiscoveryStage.PAYLOAD_GUARD,
                DiscoveryStage.PAYLOAD_MONOCHROME,
                -> {
                    onLifecycleLog("TRACK RELEASED during ${stage.label} — continuing with global discovery")
                }
            }
        }
    }

    fun updateLockedAggregateMonitor(
        locked: BlobDetectionResult.Locked?,
        lockedAggregateBrightness: Float,
    ) {
        if (locked == null) return
        lockedFramesCount++
        if (lockedFramesCount == 1) {
            lockedAggMin = lockedAggregateBrightness
            lockedAggMax = lockedAggregateBrightness
        } else {
            lockedAggMin = if (lockedAggregateBrightness < lockedAggMin) {
                lockedAggregateBrightness
            } else {
                lockedAggMin + (lockedAggregateBrightness - lockedAggMin) * 0.04f
            }
            lockedAggMax = if (lockedAggregateBrightness > lockedAggMax) {
                lockedAggregateBrightness
            } else {
                lockedAggMax + (lockedAggregateBrightness - lockedAggMax) * 0.04f
            }
        }
    }

    fun selectDiscoveryBrightness(
        locked: BlobDetectionResult.Locked?,
        lockedAggregateBrightness: Float,
        lastAggregateBrightness: Float,
        autoTrackingEnabled: Boolean,
        blobDetector: BlobDetector,
        discoveryDecoder: FourBFiveBDecoder,
        lastFrameTimestampNs: Long,
    ): Float {
        val globalDiscBrightness = if (autoTrackingEnabled) blobDetector.globalDiscoveryBrightness else null
        val stageNow = discoveryDecoder.stage
        val prevUsingGlobal = discoveryUsingGlobalSource
        if (stageNow == DiscoveryStage.SEEK_DISCOVERY && !discoveryDecoder.hasActiveTrainingRun) {
            val staleStaticLock = locked != null &&
                lockedFramesCount >= 12 &&
                (lockedAggMax - lockedAggMin) < 0.08f &&
                globalDiscBrightness != null
            discoveryUsingGlobalSource = autoTrackingEnabled && (locked == null || staleStaticLock)
        } else if (autoTrackingEnabled && locked == null && stageNow != DiscoveryStage.PAYLOAD_PARALLEL) {
            discoveryUsingGlobalSource = true
        }
        val discoveryBrightness = if (discoveryUsingGlobalSource) {
            globalDiscBrightness ?: if (stageNow == DiscoveryStage.SEEK_DISCOVERY) {
                0f
            } else {
                // Never inject a synthetic 0.0 dropout mid-decode if the global modulation grid
                // transiently returned null on a lock-transition frame.
                lastAggregateBrightness
            }
        } else {
            lockedAggregateBrightness
        }
        if (discoveryUsingGlobalSource != prevUsingGlobal &&
            stageNow == DiscoveryStage.SEEK_DISCOVERY &&
            !discoveryDecoder.hasActiveTrainingRun
        ) {
            discoveryDecoder.reset()
            if (lastFrameTimestampNs > 0L && discoveryBrightness >= 0.08f) {
                discoveryDecoder.process(lastFrameTimestampNs, 0f)
            }
        }
        return discoveryBrightness
    }

    fun resolveDisplayProfile(
        discoveryDecoder: FourBFiveBDecoder,
        lastCaptureIdleActive: Boolean,
        lastCapturedProfile: OpticalProfile?,
    ): OpticalProfile? = discoveryDecoder.activeDescriptor?.profile
        ?: (if (wasTrackerLocked) lockedStripProfile else null)
        ?: if (discoveryDecoder.stage == DiscoveryStage.SEEK_DISCOVERY && lastCaptureIdleActive) {
            lastCapturedProfile
        } else {
            null
        }

    private fun regionsApproximatelyEqual(
        a: List<BlobRegion>,
        b: List<BlobRegion>,
    ): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) {
            val dx = a[i].center.x - b[i].center.x
            val dy = a[i].center.y - b[i].center.y
            if (dx * dx + dy * dy > 0.0004f) return false
        }
        return true
    }

    private fun isLockedTargetSwitched(
        prev: List<BlobRegion>,
        next: List<BlobRegion>,
        prevAngleDeg: Float,
        nextAngleDeg: Float,
        prevPitchPx: Float,
        nextPitchPx: Float,
    ): Boolean {
        if (prev.size != next.size) return true
        if (prev.isEmpty()) return false
        var prevX = 0f
        var prevY = 0f
        var nextX = 0f
        var nextY = 0f
        for (i in prev.indices) {
            prevX += prev[i].center.x
            prevY += prev[i].center.y
            nextX += next[i].center.x
            nextY += next[i].center.y
        }
        val inv = 1f / prev.size
        val dx = (nextX - prevX) * inv
        val dy = (nextY - prevY) * inv
        val distSq = dx * dx + dy * dy
        if (distSq > 0.04f) return true // > 20% viewport jump -> different emitter
        if (distSq > 0.0144f) {
            if (prevAngleDeg.isFinite() && nextAngleDeg.isFinite()) {
                var angleDelta = kotlin.math.abs(nextAngleDeg - prevAngleDeg) % 180f
                if (angleDelta > 90f) angleDelta = 180f - angleDelta
                if (angleDelta > 22f) return true
            }
            if (prevPitchPx > 1f && nextPitchPx > 1f) {
                val ratio = nextPitchPx / prevPitchPx
                if (ratio < 0.72f || ratio > 1.38f) return true
            }
        }
        return false
    }
}
