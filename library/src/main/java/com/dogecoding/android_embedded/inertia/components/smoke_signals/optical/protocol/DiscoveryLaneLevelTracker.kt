package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobSampler
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.FrameBlobSnapshot
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.RoiBlobSampler

/**
 * Tracks per-slot luminance observations during Discovery v1 (`TRAINING`, `READING_DESCRIPTOR`,
 * `PAYLOAD_GUARD`) and buffers the previous frame's slot luminance so [ParallelLaneDecoder] starts
 * with calibrated per-lane LOW/HIGH baselines and clean Cell 0 edge interpolation.
 */
internal class DiscoveryLaneLevelTracker {
    private var capacity: Int = 4
    private var discLaneLow = FloatArray(4)
    private var discLaneHigh = FloatArray(4)
    private var discLaneHasLow = BooleanArray(4)
    private var discLaneHasHigh = BooleanArray(4)

    var prevFrameLaneVals = FloatArray(4)
        private set
    var prevFrameLaneCount: Int = 0
        private set
    var prevFrameLaneTs: Long = 0L
        private set

    var scratchLaneVals = FloatArray(4)
        private set
    private var scratchLogicalLaneVals = FloatArray(4)
    private var scratchPrevLogicalLaneVals = FloatArray(4)

    fun ensureCapacity(count: Int) {
        val target = count.coerceAtLeast(1)
        if (capacity >= target) return
        capacity = target
        discLaneLow = FloatArray(target)
        discLaneHigh = FloatArray(target)
        discLaneHasLow = BooleanArray(target)
        discLaneHasHigh = BooleanArray(target)
        prevFrameLaneVals = FloatArray(target)
        prevFrameLaneCount = 0
        prevFrameLaneTs = 0L
        scratchLaneVals = FloatArray(target)
        scratchLogicalLaneVals = FloatArray(target)
        scratchPrevLogicalLaneVals = FloatArray(target)
    }

    fun resetCalibration() {
        discLaneLow.fill(0f)
        discLaneHigh.fill(0f)
        discLaneHasLow.fill(false)
        discLaneHasHigh.fill(false)
    }

    fun resetPrevFrame() {
        prevFrameLaneTs = 0L
        prevFrameLaneCount = 0
    }

    fun captureFromSnapshot(snapshot: FrameBlobSnapshot) {
        val count = snapshot.channels.size
        if (count <= 0) return
        ensureCapacity(count)
        for (i in 0 until count) {
            scratchLaneVals[i] = snapshot.channels[i].luminance
        }
    }

    fun commitPrevFrame(channelCount: Int, timestampNs: Long) {
        if (channelCount <= 0) return
        for (i in 0 until channelCount) {
            prevFrameLaneVals[i] = scratchLaneVals[i]
        }
        prevFrameLaneCount = channelCount
        prevFrameLaneTs = timestampNs
    }

    /**
     * Records per-slot LOW/HIGH levels during discovery and triggers adaptive ROI calibration.
     * Returns `true` when a `PAYLOAD_GUARD` handover interior sample was accepted (so RGB handover
     * calibration can accumulate on the exact same frames).
     */
    fun observeDiscoveryLevels(
        stage: DiscoveryStage,
        timestampNs: Long,
        aggregateBrightness: Float,
        snapshot: FrameBlobSnapshot,
        discoveryDecoder: FourBFiveBDecoder,
        blobSampler: BlobSampler,
        recalibrateLockedAtPayloadStart: Boolean,
    ): Boolean {
        val count = snapshot.channels.size
        if (count == 0) return false
        ensureCapacity(count)

        val lo = discoveryDecoder.lowLevel
        val hi = discoveryDecoder.highLevel
        val contrast = hi - lo
        val mid = (lo + hi) * 0.5f

        when (stage) {
            DiscoveryStage.TRAINING,
            DiscoveryStage.READING_DESCRIPTOR,
            -> {
                if (contrast < 0.08f) return false
                val clearlyHigh = aggregateBrightness >= mid + contrast * 0.22f
                val clearlyLow = aggregateBrightness <= mid - contrast * 0.22f
                if (clearlyHigh) {
                    if (blobSampler is RoiBlobSampler && blobSampler.autoAdaptive) {
                        blobSampler.calibrateFromDiscovery(isAllOn = true, snapshot = snapshot)
                    }
                    for (i in 0 until count) {
                        val v = snapshot.channels[i].luminance
                        discLaneHigh[i] = if (discLaneHasHigh[i]) {
                            discLaneHigh[i] * 0.70f + v * 0.30f
                        } else {
                            v
                        }
                        discLaneHasHigh[i] = true
                    }
                } else if (clearlyLow) {
                    if (blobSampler is RoiBlobSampler && blobSampler.autoAdaptive) {
                        blobSampler.calibrateFromDiscovery(isAllOn = false, snapshot = snapshot)
                    }
                    for (i in 0 until count) {
                        val v = snapshot.channels[i].luminance
                        discLaneLow[i] = if (discLaneHasLow[i]) {
                            discLaneLow[i] * 0.70f + v * 0.30f
                        } else {
                            v
                        }
                        discLaneHasLow[i] = true
                    }
                }
                return false
            }

            DiscoveryStage.PAYLOAD_GUARD -> {
                if (discoveryDecoder.isInHandoverInterior(timestampNs) &&
                    (recalibrateLockedAtPayloadStart || contrast < 0.08f || aggregateBrightness <= mid)
                ) {
                    if (blobSampler is RoiBlobSampler && blobSampler.autoAdaptive) {
                        blobSampler.calibrateFromDiscovery(isAllOn = false, snapshot = snapshot)
                    }
                    for (i in 0 until count) {
                        val v = snapshot.channels[i].luminance
                        discLaneLow[i] = if (discLaneHasLow[i]) {
                            discLaneLow[i] * 0.70f + v * 0.30f
                        } else {
                            v
                        }
                        discLaneHasLow[i] = true
                    }
                    return true
                }
                return false
            }

            else -> return false
        }
    }

    fun resolveInitialParallelLaneLevels(
        laneCount: Int,
        slotCount: Int,
        discoveryLowLevel: Float,
        discoveryHighLevel: Float,
        crosstalkAlpha: Float = 0f,
    ): InitialParallelLaneLevels {
        val rawLow = FloatArray(laneCount)
        val rawHigh = FloatArray(laneCount)
        val outAwaitingHigh = BooleanArray(laneCount)

        val calCount = minOf(slotCount, capacity)
        var sumLo = 0f
        var countLo = 0
        var sumHi = 0f
        var countHi = 0
        for (i in 0 until calCount) {
            if (discLaneHasLow[i]) {
                sumLo += discLaneLow[i]
                countLo++
            }
            if (discLaneHasHigh[i]) {
                sumHi += discLaneHigh[i]
                countHi++
            }
        }
        val discContrast = (discoveryHighLevel - discoveryLowLevel).coerceAtLeast(0.10f)
        val uncalibratedSeedSpan = discContrast.coerceIn(0.10f, 0.16f)
        val fallbackLo = if (countLo > 0) sumLo / countLo else discoveryLowLevel
        val fallbackHi = if (countHi > 0) {
            sumHi / countHi
        } else {
            (fallbackLo + uncalibratedSeedSpan).coerceAtMost(1f)
        }

        for (l in 0 until laneCount) {
            val start = (l * slotCount) / laneCount
            val end = ((l + 1) * slotCount) / laneCount
            var laneLoSum = 0f
            var laneLoCount = 0
            var laneHiSum = 0f
            var laneHiCount = 0
            for (s in start until end) {
                if (s < calCount && discLaneHasLow[s]) {
                    laneLoSum += discLaneLow[s]
                    laneLoCount++
                }
                if (s < calCount && discLaneHasHigh[s]) {
                    laneHiSum += discLaneHigh[s]
                    laneHiCount++
                }
            }
            val lo = if (laneLoCount > 0) laneLoSum / laneLoCount else fallbackLo
            val awaitingHi = (laneHiCount == 0)
            val rawHi = if (laneHiCount > 0) {
                laneHiSum / laneHiCount
            } else if (countHi > 0 && fallbackHi - lo >= 0.08f) {
                fallbackHi
            } else {
                // Seed conservatively just above minContrast when this lane has never seen a
                // locked HIGH frame (e.g. just switched from global discovery at DescriptorValidated):
                // ParallelLaneDecoder's awaitingHighCalibration fast peak capture snaps UP to
                // any true HIGH (0.20..1.00) on the very first HIGH frame.
                (lo + uncalibratedSeedSpan).coerceAtMost(1f)
            }
            val hi = if (rawHi - lo >= 0.08f) rawHi else (lo + uncalibratedSeedSpan).coerceAtMost(1f)
            rawLow[l] = lo
            rawHigh[l] = hi
            outAwaitingHigh[l] = awaitingHi
        }

        if (crosstalkAlpha > 0f && laneCount >= 2) {
            val outLow = FloatArray(laneCount)
            val outHigh = FloatArray(laneCount)
            CutoutFrameSampler.deconvolveAdjacentLanes(rawLow, outLow, laneCount, crosstalkAlpha)
            CutoutFrameSampler.deconvolveAdjacentLanes(rawHigh, outHigh, laneCount, crosstalkAlpha)
            for (l in 0 until laneCount) {
                if (outHigh[l] - outLow[l] < 0.08f) {
                    outHigh[l] = (outLow[l] + uncalibratedSeedSpan).coerceAtMost(1f)
                }
            }
            return InitialParallelLaneLevels(outLow, outHigh, outAwaitingHigh)
        }
        return InitialParallelLaneLevels(rawLow, rawHigh, outAwaitingHigh)
    }

    fun preparePrevLogicalLanes(
        expectedLanes: Int,
        crosstalkAlpha: Float,
        sampler: CutoutFrameSampler,
    ): FloatArray? {
        if (prevFrameLaneTs <= 0L || prevFrameLaneCount < expectedLanes) return null
        CutoutFrameSampler.mapSlotsToLogicalLanes(
            slotVals = prevFrameLaneVals,
            slotCount = prevFrameLaneCount,
            logicalOut = scratchPrevLogicalLaneVals,
            laneCount = expectedLanes,
        )
        sampler.deconvolveInPlaceIfNeeded(
            logicalVals = scratchPrevLogicalLaneVals,
            laneCount = expectedLanes,
            crosstalkAlpha = crosstalkAlpha,
        )
        return scratchPrevLogicalLaneVals
    }

    fun prepareCurrentLogicalLanes(
        channelCount: Int,
        expectedLanes: Int,
        crosstalkAlpha: Float,
        sampler: CutoutFrameSampler,
    ): FloatArray {
        CutoutFrameSampler.mapSlotsToLogicalLanes(
            slotVals = scratchLaneVals,
            slotCount = channelCount,
            logicalOut = scratchLogicalLaneVals,
            laneCount = expectedLanes,
        )
        return sampler.deconvolveLanesIfNeeded(
            logicalVals = scratchLogicalLaneVals,
            laneCount = expectedLanes,
            crosstalkAlpha = crosstalkAlpha,
        )
    }

    fun startParallelPayload(
        expectedLanes: Int,
        slotCount: Int,
        payloadStartNs: Long,
        discoveryLowLevel: Float,
        discoveryHighLevel: Float,
        crosstalkAlpha: Float,
        sampler: CutoutFrameSampler,
        parallelLaneDecoder: ParallelLaneDecoder,
    ): InitialParallelLaneLevels {
        val initLevels = resolveInitialParallelLaneLevels(
            laneCount = expectedLanes,
            slotCount = slotCount,
            discoveryLowLevel = discoveryLowLevel,
            discoveryHighLevel = discoveryHighLevel,
            crosstalkAlpha = crosstalkAlpha,
        )
        val prevLogical = preparePrevLogicalLanes(
            expectedLanes = expectedLanes,
            crosstalkAlpha = crosstalkAlpha,
            sampler = sampler,
        )
        parallelLaneDecoder.start(
            laneCount = expectedLanes,
            payloadStartNs = payloadStartNs,
            initialLaneLow = initLevels.low,
            initialLaneHigh = initLevels.high,
            prevFrameTimestampNs = if (prevLogical != null) prevFrameLaneTs else 0L,
            prevFrameValues = prevLogical,
            awaitingHighCalibration = initLevels.awaitingHighCalibration,
        )
        return initLevels
    }
}
