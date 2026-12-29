package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.FrameBlobSnapshot

/**
 * Buffers per-slot (and shift-invariant 1-region cutout) RGB samples across Discovery v1 and the
 * 50 ms LOW handover, back-projects them onto the known 8-color discovery palette (`W, Y, C, M,
 * G, R, B, OFF`) to calibrate [RgbPrototypeDemapper], and converts per-frame RGB samples into
 * `3 * regionCount` payload stream values for [ParallelLaneDecoder].
 */
internal class RgbDiscoveryCalibrator {
    private var capacity: Int = 4
    private var scratchSlotR = FloatArray(4)
    private var scratchSlotG = FloatArray(4)
    private var scratchSlotB = FloatArray(4)
    private var prevFrameSlotR = FloatArray(4)
    private var prevFrameSlotG = FloatArray(4)
    private var prevFrameSlotB = FloatArray(4)
    private var scratchLogicalR = FloatArray(4)
    private var scratchLogicalG = FloatArray(4)
    private var scratchLogicalB = FloatArray(4)
    private var scratchDeconvR = FloatArray(4)
    private var scratchDeconvG = FloatArray(4)
    private var scratchDeconvB = FloatArray(4)
    private var scratchRgbStreams = FloatArray(12)
    private var scratchPrevRgbStreams = FloatArray(12)

    private var rgbRingTs = LongArray(RGB_RING_CAPACITY)
    private var rgbRingSlots = IntArray(RGB_RING_CAPACITY)
    private var rgbRingR = FloatArray(RGB_RING_CAPACITY * 4)
    private var rgbRingG = FloatArray(RGB_RING_CAPACITY * 4)
    private var rgbRingB = FloatArray(RGB_RING_CAPACITY * 4)
    private var rgbRingHasCutout = BooleanArray(RGB_RING_CAPACITY)
    private var rgbRingCutoutR = FloatArray(RGB_RING_CAPACITY)
    private var rgbRingCutoutG = FloatArray(RGB_RING_CAPACITY)
    private var rgbRingCutoutB = FloatArray(RGB_RING_CAPACITY)
    private var rgbRingHead = 0
    private var rgbRingCount = 0

    var rgbDiscoveryRingPreserved: Boolean = false
    var activeRgbUsingPrototypes: Boolean = false

    private var discDiscoveryStartNs: Long = 0L
    private var discDescriptorEndNs: Long = 0L
    private var discPayloadStartNs: Long = 0L
    private var discPrefixCells: Int = DiscoveryProtocol.PREFIX_CELLS
    private var discHandoverLowR = FloatArray(4)
    private var discHandoverLowG = FloatArray(4)
    private var discHandoverLowB = FloatArray(4)
    private var discHandoverLowCount: Int = 0
    private var discRgbRecordedSlots: Int = 0
    private val rgbDemapper = RgbPrototypeDemapper()

    val hasRingSamples: Boolean
        get() = rgbRingCount > 0

    fun ensureCapacity(count: Int) {
        val target = count.coerceAtLeast(1)
        if (capacity >= target) return
        capacity = target
        scratchSlotR = FloatArray(target)
        scratchSlotG = FloatArray(target)
        scratchSlotB = FloatArray(target)
        prevFrameSlotR = FloatArray(target)
        prevFrameSlotG = FloatArray(target)
        prevFrameSlotB = FloatArray(target)
        scratchLogicalR = FloatArray(target)
        scratchLogicalG = FloatArray(target)
        scratchLogicalB = FloatArray(target)
        scratchDeconvR = FloatArray(target)
        scratchDeconvG = FloatArray(target)
        scratchDeconvB = FloatArray(target)
        scratchRgbStreams = FloatArray(target * DiscoveryProtocol.RGB_CHANNELS_PER_REGION)
        scratchPrevRgbStreams = FloatArray(target * DiscoveryProtocol.RGB_CHANNELS_PER_REGION)
        rgbRingR = FloatArray(RGB_RING_CAPACITY * target)
        rgbRingG = FloatArray(RGB_RING_CAPACITY * target)
        rgbRingB = FloatArray(RGB_RING_CAPACITY * target)
        discHandoverLowR = FloatArray(target)
        discHandoverLowG = FloatArray(target)
        discHandoverLowB = FloatArray(target)
        reset()
    }

    fun reset() {
        rgbRingHead = 0
        rgbRingCount = 0
        rgbRingHasCutout.fill(false)
        rgbDiscoveryRingPreserved = false
        clearHandoverAndDemapper()
    }

    /**
     * Preserves the discovery RGB ring buffer while clearing handover accumulators and prototypes,
     * so collapsing multi-slot regions (e.g. 8->1 / 8->4 / 8->2) at `DescriptorValidated` can
     * still calibrate 8-color RGB prototypes from the same physical strip.
     */
    fun resetPreservingRing() {
        clearHandoverAndDemapper()
        rgbDiscoveryRingPreserved = true
    }

    fun resetDemapperOnly() {
        rgbDemapper.reset()
        activeRgbUsingPrototypes = false
    }

    private fun clearHandoverAndDemapper() {
        discHandoverLowR.fill(0f)
        discHandoverLowG.fill(0f)
        discHandoverLowB.fill(0f)
        discHandoverLowCount = 0
        discRgbRecordedSlots = 0
        rgbDemapper.reset()
        activeRgbUsingPrototypes = false
    }

    fun recordDiscoveryTiming(
        discoveryStartNs: Long,
        descriptorEndNs: Long,
        payloadStartNs: Long,
        prefixCells: Int,
    ) {
        discDiscoveryStartNs = discoveryStartNs
        discDescriptorEndNs = descriptorEndNs
        discPayloadStartNs = payloadStartNs
        discPrefixCells = prefixCells
        rgbDiscoveryRingPreserved = false
    }

    fun captureFromSnapshot(
        snapshot: FrameBlobSnapshot,
        singleCutoutRgbOverride: FloatArray?,
    ) {
        val count = snapshot.channels.size
        if (count <= 0) return
        ensureCapacity(count)
        for (i in 0 until count) {
            val ch = snapshot.channels[i]
            scratchSlotR[i] = ch.red
            scratchSlotG[i] = ch.green
            scratchSlotB[i] = ch.blue
        }
        if (singleCutoutRgbOverride != null) {
            scratchSlotR[0] = singleCutoutRgbOverride[0]
            scratchSlotG[0] = singleCutoutRgbOverride[1]
            scratchSlotB[0] = singleCutoutRgbOverride[2]
        }
    }

    fun commitPrevFrame(channelCount: Int) {
        if (channelCount <= 0) return
        for (i in 0 until channelCount) {
            prevFrameSlotR[i] = scratchSlotR[i]
            prevFrameSlotG[i] = scratchSlotG[i]
            prevFrameSlotB[i] = scratchSlotB[i]
        }
    }

    fun pushDiscoveryRingSample(
        timestampNs: Long,
        slotCount: Int,
        hasCutoutRgb: Boolean,
        cutoutR: Float = 0f,
        cutoutG: Float = 0f,
        cutoutB: Float = 0f,
    ) {
        if (slotCount <= 0 || slotCount > capacity) return
        val idx = rgbRingHead
        rgbRingTs[idx] = timestampNs
        rgbRingSlots[idx] = slotCount
        val base = idx * capacity
        System.arraycopy(scratchSlotR, 0, rgbRingR, base, slotCount)
        System.arraycopy(scratchSlotG, 0, rgbRingG, base, slotCount)
        System.arraycopy(scratchSlotB, 0, rgbRingB, base, slotCount)
        rgbRingHasCutout[idx] = hasCutoutRgb
        if (hasCutoutRgb) {
            rgbRingCutoutR[idx] = cutoutR
            rgbRingCutoutG[idx] = cutoutG
            rgbRingCutoutB[idx] = cutoutB
        }
        rgbRingHead = (idx + 1) % RGB_RING_CAPACITY
        if (rgbRingCount < RGB_RING_CAPACITY) rgbRingCount++
    }

    fun recordHandoverLow(slotCount: Int) {
        if (slotCount <= 0 || slotCount > capacity) return
        if (discHandoverLowCount == 0 || discRgbRecordedSlots == 0 || discRgbRecordedSlots == slotCount) {
            if (discHandoverLowCount == 0 && discRgbRecordedSlots == 0) {
                discRgbRecordedSlots = slotCount
            }
            for (i in 0 until slotCount) {
                discHandoverLowR[i] += scratchSlotR[i]
                discHandoverLowG[i] += scratchSlotG[i]
                discHandoverLowB[i] += scratchSlotB[i]
            }
            discHandoverLowCount++
        }
    }

    /**
     * Calibrates [rgbDemapper]'s per-region 8-color prototypes by back-projecting the buffered
     * per-slot RGB ring samples across all Discovery v1 cells (`W, Y, C, M, G, R`, plus `B` on
     * weight-3 profiles) and the 50 ms LOW handover (`mask = 0`).
     */
    fun calibratePrototypesFromDiscovery(
        descriptor: DiscoveryDescriptor,
        regionCount: Int,
        crosstalkAlpha: Float,
        preferSingleCutout: Boolean = false,
    ): Boolean {
        if (regionCount <= 0 || rgbRingCount == 0) {
            rgbDemapper.reset()
            return false
        }
        val basePrefixCells = DiscoveryProtocol.SYNC_TOGGLE_CELLS + descriptor.version + 2
        val extraSyncPairs = ((discPrefixCells - basePrefixCells) / 2).coerceAtLeast(0)
        val masks = DiscoveryProtocol.encodeDiscoveryRgbMasks(
            profile = descriptor.profile,
            version = descriptor.version,
            extraSyncPairs = extraSyncPairs,
        )
        val totalCells = masks.size
        val cellPeriodNs = DiscoveryProtocol.CELL_PERIOD_NS

        var hasDiscoveryCutout = false
        var maxSlotCount = 0
        for (k in 0 until rgbRingCount) {
            val idx = (rgbRingHead - 1 - k + RGB_RING_CAPACITY) % RGB_RING_CAPACITY
            val ts = rgbRingTs[idx]
            if (ts !in discDiscoveryStartNs..discPayloadStartNs) continue
            if (ts in discDiscoveryStartNs until discDescriptorEndNs && rgbRingHasCutout[idx]) {
                hasDiscoveryCutout = true
            }
            if (rgbRingSlots[idx] >= regionCount && rgbRingSlots[idx] > maxSlotCount) {
                maxSlotCount = rgbRingSlots[idx]
            }
        }
        val useCutoutTrack = regionCount == 1 && preferSingleCutout && hasDiscoveryCutout
        if (!useCutoutTrack && maxSlotCount < regionCount) {
            rgbDemapper.reset()
            return false
        }

        val cellSumR = FloatArray(totalCells * regionCount)
        val cellSumG = FloatArray(totalCells * regionCount)
        val cellSumB = FloatArray(totalCells * regionCount)
        val cellCount = IntArray(totalCells)
        val cellFallbackDist = FloatArray(totalCells) { Float.MAX_VALUE }
        val cellFallbackR = FloatArray(totalCells * regionCount)
        val cellFallbackG = FloatArray(totalCells * regionCount)
        val cellFallbackB = FloatArray(totalCells * regionCount)

        val handoverSumR = FloatArray(regionCount)
        val handoverSumG = FloatArray(regionCount)
        val handoverSumB = FloatArray(regionCount)
        var handoverCount = 0

        val handoverInteriorStart = discDescriptorEndNs + (cellPeriodNs * 16L) / 100L
        val handoverInteriorEnd = discPayloadStartNs - (cellPeriodNs * 12L) / 100L

        val tmpSlotR = FloatArray(maxOf(1, maxSlotCount))
        val tmpSlotG = FloatArray(maxOf(1, maxSlotCount))
        val tmpSlotB = FloatArray(maxOf(1, maxSlotCount))
        val tmpRegR = FloatArray(regionCount)
        val tmpRegG = FloatArray(regionCount)
        val tmpRegB = FloatArray(regionCount)

        for (k in 0 until rgbRingCount) {
            val idx = (rgbRingHead - rgbRingCount + k + RGB_RING_CAPACITY) % RGB_RING_CAPACITY
            val ts = rgbRingTs[idx]
            val inDiscovery = ts in discDiscoveryStartNs until discDescriptorEndNs
            val inHandover = !inDiscovery && ts in handoverInteriorStart..handoverInteriorEnd
            if (!inDiscovery && !inHandover) continue

            if (useCutoutTrack) {
                if (!rgbRingHasCutout[idx]) continue
                tmpRegR[0] = rgbRingCutoutR[idx]
                tmpRegG[0] = rgbRingCutoutG[idx]
                tmpRegB[0] = rgbRingCutoutB[idx]
            } else {
                val sCount = rgbRingSlots[idx]
                if (sCount < regionCount || sCount > tmpSlotR.size) continue
                val ringBase = idx * capacity
                System.arraycopy(rgbRingR, ringBase, tmpSlotR, 0, sCount)
                System.arraycopy(rgbRingG, ringBase, tmpSlotG, 0, sCount)
                System.arraycopy(rgbRingB, ringBase, tmpSlotB, 0, sCount)
                CutoutFrameSampler.mapSlotsToLogicalLanes(tmpSlotR, sCount, tmpRegR, regionCount)
                CutoutFrameSampler.mapSlotsToLogicalLanes(tmpSlotG, sCount, tmpRegG, regionCount)
                CutoutFrameSampler.mapSlotsToLogicalLanes(tmpSlotB, sCount, tmpRegB, regionCount)
            }

            if (inDiscovery) {
                val rel = ts - discDiscoveryStartNs
                val cell = (rel / cellPeriodNs).toInt()
                if (cell !in 0 until totalCells) continue
                val frac = (rel % cellPeriodNs).toFloat() / cellPeriodNs.toFloat()
                val cellBase = cell * regionCount
                if (frac in 0.22f..0.78f) {
                    for (r in 0 until regionCount) {
                        cellSumR[cellBase + r] += tmpRegR[r]
                        cellSumG[cellBase + r] += tmpRegG[r]
                        cellSumB[cellBase + r] += tmpRegB[r]
                    }
                    cellCount[cell]++
                } else if (frac in 0.08f..0.92f) {
                    val dist = kotlin.math.abs(frac - 0.5f)
                    if (dist < cellFallbackDist[cell]) {
                        cellFallbackDist[cell] = dist
                        for (r in 0 until regionCount) {
                            cellFallbackR[cellBase + r] = tmpRegR[r]
                            cellFallbackG[cellBase + r] = tmpRegG[r]
                            cellFallbackB[cellBase + r] = tmpRegB[r]
                        }
                    }
                }
            } else {
                for (r in 0 until regionCount) {
                    handoverSumR[r] += tmpRegR[r]
                    handoverSumG[r] += tmpRegG[r]
                    handoverSumB[r] += tmpRegB[r]
                }
                handoverCount++
            }
        }

        val protoSumR = FloatArray(regionCount * 8)
        val protoSumG = FloatArray(regionCount * 8)
        val protoSumB = FloatArray(regionCount * 8)
        val protoCounts = IntArray(regionCount * 8)

        val regR = FloatArray(regionCount)
        val regG = FloatArray(regionCount)
        val regB = FloatArray(regionCount)
        val decR = FloatArray(regionCount)
        val decG = FloatArray(regionCount)
        val decB = FloatArray(regionCount)

        val regDarkFloor = FloatArray(regionCount) { Float.MAX_VALUE }
        val regBrightCeil = FloatArray(regionCount)
        val hasCell = BooleanArray(totalCells)
        val cellUseR = Array(totalCells) { FloatArray(regionCount) }
        val cellUseG = Array(totalCells) { FloatArray(regionCount) }
        val cellUseB = Array(totalCells) { FloatArray(regionCount) }

        for (c in 0 until totalCells) {
            val n = cellCount[c]
            val hasFallback = n == 0 && cellFallbackDist[c] < Float.MAX_VALUE
            if (n == 0 && !hasFallback) continue
            val cellBase = c * regionCount
            if (n > 0) {
                val inv = 1f / n.toFloat()
                for (r in 0 until regionCount) {
                    regR[r] = cellSumR[cellBase + r] * inv
                    regG[r] = cellSumG[cellBase + r] * inv
                    regB[r] = cellSumB[cellBase + r] * inv
                }
            } else {
                for (r in 0 until regionCount) {
                    regR[r] = cellFallbackR[cellBase + r]
                    regG[r] = cellFallbackG[cellBase + r]
                    regB[r] = cellFallbackB[cellBase + r]
                }
            }
            val useR: FloatArray
            val useG: FloatArray
            val useB: FloatArray
            if (crosstalkAlpha > 0f && regionCount >= 2) {
                CutoutFrameSampler.deconvolveAdjacentLanes(regR, decR, regionCount, crosstalkAlpha)
                CutoutFrameSampler.deconvolveAdjacentLanes(regG, decG, regionCount, crosstalkAlpha)
                CutoutFrameSampler.deconvolveAdjacentLanes(regB, decB, regionCount, crosstalkAlpha)
                useR = decR; useG = decG; useB = decB
            } else {
                useR = regR; useG = regG; useB = regB
            }
            hasCell[c] = true
            System.arraycopy(useR, 0, cellUseR[c], 0, regionCount)
            System.arraycopy(useG, 0, cellUseG[c], 0, regionCount)
            System.arraycopy(useB, 0, cellUseB[c], 0, regionCount)
            val mask = masks[c]
            for (r in 0 until regionCount) {
                val p = maxOf(useR[r], useG[r], useB[r])
                if (mask == 0) {
                    if (p < regDarkFloor[r]) regDarkFloor[r] = p
                } else {
                    if (p > regBrightCeil[r]) regBrightCeil[r] = p
                }
            }
        }

        if (handoverCount > 0) {
            val inv = 1f / handoverCount.toFloat()
            for (r in 0 until regionCount) {
                regR[r] = handoverSumR[r] * inv
                regG[r] = handoverSumG[r] * inv
                regB[r] = handoverSumB[r] * inv
            }
            val useR: FloatArray
            val useG: FloatArray
            val useB: FloatArray
            if (crosstalkAlpha > 0f && regionCount >= 2) {
                CutoutFrameSampler.deconvolveAdjacentLanes(regR, decR, regionCount, crosstalkAlpha)
                CutoutFrameSampler.deconvolveAdjacentLanes(regG, decG, regionCount, crosstalkAlpha)
                CutoutFrameSampler.deconvolveAdjacentLanes(regB, decB, regionCount, crosstalkAlpha)
                useR = decR; useG = decG; useB = decB
            } else {
                useR = regR; useG = regG; useB = regB
            }
            for (r in 0 until regionCount) {
                val p = maxOf(useR[r], useG[r], useB[r])
                if (p < regDarkFloor[r]) regDarkFloor[r] = p
                val idx = r * 8
                protoSumR[idx] += useR[r] * 2f
                protoSumG[idx] += useG[r] * 2f
                protoSumB[idx] += useB[r] * 2f
                protoCounts[idx] += 2
            }
        }

        for (c in 0 until totalCells) {
            if (!hasCell[c]) continue
            val mask = masks[c]
            val useR = cellUseR[c]
            val useG = cellUseG[c]
            val useB = cellUseB[c]
            for (r in 0 until regionCount) {
                val floor = if (regDarkFloor[r] < Float.MAX_VALUE) regDarkFloor[r] else 0f
                val span = (regBrightCeil[r] - floor).coerceAtLeast(0f)
                val p = maxOf(useR[r], useG[r], useB[r])
                if (span >= 0.12f) {
                    if (mask != 0 && p < floor + span * 0.25f) continue
                    if (mask == 0 && p > floor + span * 0.40f) continue
                }
                val idx = r * 8 + mask
                protoSumR[idx] += useR[r]
                protoSumG[idx] += useG[r]
                protoSumB[idx] += useB[r]
                protoCounts[idx]++
            }
        }

        return rgbDemapper.calibrate(regionCount, protoSumR, protoSumG, protoSumB, protoCounts)
    }

    /**
     * Fallback RGB stream level initializer used when per-region discovery prototypes were not
     * recorded (e.g. first burst after tracker re-locked at [FourBFiveBDecodeEvent.DescriptorValidated]).
     * Seeds LOW from handover RGB and enables `awaitingHighCalibration` fast peak capture.
     */
    fun resolveFallbackStreamLevels(
        regionCount: Int,
        slotCount: Int,
        discoveryLowLevel: Float,
        discoveryHighLevel: Float,
        crosstalkAlpha: Float,
    ): InitialParallelLaneLevels {
        val streamCount = regionCount * DiscoveryProtocol.RGB_CHANNELS_PER_REGION
        val outLow = FloatArray(streamCount)
        val outHigh = FloatArray(streamCount)
        val outAwait = BooleanArray(streamCount) { true }
        val discContrast = (discoveryHighLevel - discoveryLowLevel).coerceIn(0.10f, 0.16f)

        val regLoR = FloatArray(regionCount)
        val regLoG = FloatArray(regionCount)
        val regLoB = FloatArray(regionCount)
        if (discHandoverLowCount > 0 && slotCount >= regionCount) {
            val inv = 1f / discHandoverLowCount.toFloat()
            val slotLoR = FloatArray(slotCount) { discHandoverLowR[it] * inv }
            val slotLoG = FloatArray(slotCount) { discHandoverLowG[it] * inv }
            val slotLoB = FloatArray(slotCount) { discHandoverLowB[it] * inv }
            CutoutFrameSampler.mapSlotsToLogicalLanes(slotLoR, slotCount, regLoR, regionCount)
            CutoutFrameSampler.mapSlotsToLogicalLanes(slotLoG, slotCount, regLoG, regionCount)
            CutoutFrameSampler.mapSlotsToLogicalLanes(slotLoB, slotCount, regLoB, regionCount)
            if (crosstalkAlpha > 0f && regionCount >= 2) {
                val tmpR = FloatArray(regionCount)
                val tmpG = FloatArray(regionCount)
                val tmpB = FloatArray(regionCount)
                CutoutFrameSampler.deconvolveAdjacentLanes(regLoR, tmpR, regionCount, crosstalkAlpha)
                CutoutFrameSampler.deconvolveAdjacentLanes(regLoG, tmpG, regionCount, crosstalkAlpha)
                CutoutFrameSampler.deconvolveAdjacentLanes(regLoB, tmpB, regionCount, crosstalkAlpha)
                System.arraycopy(tmpR, 0, regLoR, 0, regionCount)
                System.arraycopy(tmpG, 0, regLoG, 0, regionCount)
                System.arraycopy(tmpB, 0, regLoB, 0, regionCount)
            }
        }
        for (r in 0 until regionCount) {
            val base = r * 3
            outLow[base] = regLoR[r]
            outLow[base + 1] = regLoG[r]
            outLow[base + 2] = regLoB[r]
            outHigh[base] = (regLoR[r] + discContrast).coerceAtMost(1f)
            outHigh[base + 1] = (regLoG[r] + discContrast).coerceAtMost(1f)
            outHigh[base + 2] = (regLoB[r] + discContrast).coerceAtMost(1f)
        }
        return InitialParallelLaneLevels(outLow, outHigh, outAwait)
    }

    fun buildCurrentPayloadStreams(
        slotCount: Int,
        regionCount: Int,
        crosstalkAlpha: Float,
    ): FloatArray {
        buildPayloadStreams(
            slotR = scratchSlotR,
            slotG = scratchSlotG,
            slotB = scratchSlotB,
            slotCount = slotCount,
            regionCount = regionCount,
            crosstalkAlpha = crosstalkAlpha,
            usePrototypes = activeRgbUsingPrototypes,
            outStreams = scratchRgbStreams,
        )
        return scratchRgbStreams
    }

    fun buildPrevPayloadStreams(
        prevFrameLaneCount: Int,
        regionCount: Int,
        crosstalkAlpha: Float,
        usePrototypes: Boolean,
    ): FloatArray {
        buildPayloadStreams(
            slotR = prevFrameSlotR,
            slotG = prevFrameSlotG,
            slotB = prevFrameSlotB,
            slotCount = prevFrameLaneCount,
            regionCount = regionCount,
            crosstalkAlpha = crosstalkAlpha,
            usePrototypes = usePrototypes,
            outStreams = scratchPrevRgbStreams,
        )
        return scratchPrevRgbStreams
    }

    fun startParallelPayload(
        descriptor: DiscoveryDescriptor,
        payloadStartNs: Long,
        slotCount: Int,
        crosstalkAlpha: Float,
        wasRecalibrating: Boolean,
        preferSingleCutout: Boolean,
        discoveryLowLevel: Float,
        discoveryHighLevel: Float,
        laneLevelTracker: DiscoveryLaneLevelTracker,
        parallelLaneDecoder: ParallelLaneDecoder,
    ): Boolean {
        val wasPreservedRgbRing = rgbDiscoveryRingPreserved
        rgbDiscoveryRingPreserved = false
        val regionCount = descriptor.laneCount
        val streamCount = descriptor.streamCount
        val calibratedPrototypes = if (!wasRecalibrating || wasPreservedRgbRing) {
            calibratePrototypesFromDiscovery(
                descriptor = descriptor,
                regionCount = regionCount,
                crosstalkAlpha = crosstalkAlpha,
                preferSingleCutout = preferSingleCutout,
            )
        } else {
            resetDemapperOnly()
            false
        }
        activeRgbUsingPrototypes = calibratedPrototypes

        val initLo: FloatArray
        val initHi: FloatArray
        val initAwait: BooleanArray
        if (calibratedPrototypes) {
            initLo = FloatArray(streamCount)
            initHi = FloatArray(streamCount) { 1f }
            initAwait = BooleanArray(streamCount)
        } else {
            val fallbackLevels = resolveFallbackStreamLevels(
                regionCount = regionCount,
                slotCount = slotCount,
                discoveryLowLevel = discoveryLowLevel,
                discoveryHighLevel = discoveryHighLevel,
                crosstalkAlpha = crosstalkAlpha,
            )
            initLo = fallbackLevels.low
            initHi = fallbackLevels.high
            initAwait = fallbackLevels.awaitingHighCalibration
        }

        val usePrev = laneLevelTracker.prevFrameLaneTs > 0L && laneLevelTracker.prevFrameLaneCount >= regionCount
        val prevStreams = if (usePrev) {
            buildPrevPayloadStreams(
                prevFrameLaneCount = laneLevelTracker.prevFrameLaneCount,
                regionCount = regionCount,
                crosstalkAlpha = crosstalkAlpha,
                usePrototypes = calibratedPrototypes,
            )
        } else {
            null
        }

        parallelLaneDecoder.start(
            laneCount = streamCount,
            payloadStartNs = payloadStartNs,
            initialLaneLow = initLo,
            initialLaneHigh = initHi,
            prevFrameTimestampNs = if (usePrev) laneLevelTracker.prevFrameLaneTs else 0L,
            prevFrameValues = prevStreams,
            awaitingHighCalibration = initAwait,
        )
        return calibratedPrototypes
    }

    /**
     * Maps physical-slot `(R, G, B)` arrays to `3 * regionCount` logical stream values (either soft
     * 8-prototype probabilities in `[0f, 1f]` when [usePrototypes] is true, or raw deconvolved
     * per-channel values otherwise).
     */
    private fun buildPayloadStreams(
        slotR: FloatArray,
        slotG: FloatArray,
        slotB: FloatArray,
        slotCount: Int,
        regionCount: Int,
        crosstalkAlpha: Float,
        usePrototypes: Boolean,
        outStreams: FloatArray,
    ) {
        CutoutFrameSampler.mapSlotsToLogicalLanes(slotR, slotCount, scratchLogicalR, regionCount)
        CutoutFrameSampler.mapSlotsToLogicalLanes(slotG, slotCount, scratchLogicalG, regionCount)
        CutoutFrameSampler.mapSlotsToLogicalLanes(slotB, slotCount, scratchLogicalB, regionCount)
        val regR: FloatArray
        val regG: FloatArray
        val regB: FloatArray
        if (crosstalkAlpha > 0f && regionCount >= 2) {
            CutoutFrameSampler.deconvolveAdjacentLanes(scratchLogicalR, scratchDeconvR, regionCount, crosstalkAlpha)
            CutoutFrameSampler.deconvolveAdjacentLanes(scratchLogicalG, scratchDeconvG, regionCount, crosstalkAlpha)
            CutoutFrameSampler.deconvolveAdjacentLanes(scratchLogicalB, scratchDeconvB, regionCount, crosstalkAlpha)
            regR = scratchDeconvR
            regG = scratchDeconvG
            regB = scratchDeconvB
        } else {
            regR = scratchLogicalR
            regG = scratchLogicalG
            regB = scratchLogicalB
        }
        if (usePrototypes && rgbDemapper.isCalibrated) {
            rgbDemapper.demap(regR, regG, regB, outStreams)
        } else {
            for (r in 0 until regionCount) {
                val base = r * 3
                outStreams[base] = regR[r]
                outStreams[base + 1] = regG[r]
                outStreams[base + 2] = regB[r]
            }
        }
    }

    companion object {
        const val RGB_RING_CAPACITY = 160
    }
}
