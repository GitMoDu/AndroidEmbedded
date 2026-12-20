package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision

import kotlin.math.max

/**
 * Samples the `N` optical lane regions (`N in {1, 2, 4, 8, 16, 32, 64}`) from a [LuminanceFrame].
 */
interface BlobSampler {
    fun sample(frame: LuminanceFrame, regions: List<BlobRegion>): FrameBlobSnapshot
    fun reset()
}

/**
 * Hysteresis threshold settings for converting normalized luminance [0f, 1f] to logical HIGH/LOW.
 * Using separate [highThreshold] and [lowThreshold] prevents jitter near transitions.
 */
data class ThresholdConfig(
    val lowThreshold: Float = 0.27f,
    val highThreshold: Float = 0.43f,
) {
    init {
        require(lowThreshold in 0f..1f) { "lowThreshold must be in [0, 1]" }
        require(highThreshold in 0f..1f) { "highThreshold must be in [0, 1]" }
        require(lowThreshold <= highThreshold) { "lowThreshold must be <= highThreshold" }
    }
}

/**
 * Samples Y-luminance inside each [BlobRegion] using a dense circular grid kernel mapped through
 * `PreviewView`'s `fillCenter` transform, dynamically supporting any lane count (`1..64`):
 *
 * 1. **Auto-Adaptive Mode (`autoAdaptive = true`, default in live scanner):**
 *    - Subtracts each slot's **local perpendicular dark background** (sampled perpendicular to the
 *      1D strip axis so neighboring lit LEDs never contaminate the background estimate).
 *    - Maintains both **global** (`globalOff`, `globalOn`) and **per-slot** (`slotOff[i]`,
 *      `slotOn[i]`) signal envelopes calibrated continuously from global-brightness discovery pulses,
 *      handover LOW frames, and ongoing N-lane Direct-NRZ activity (supporting both OFF=0 and non-zero
 *      LOW pedestal modulation).
 *    - Applies per-slot adaptive hysteresis around the blended global/per-slot midpoint, handling
 *      bright rooms, low-brightness LEDs, and optical vignetting automatically.
 *
 * 2. **Manual Threshold Mode (`autoAdaptive = false`):**
 *    - Compares raw core mean luminance directly against [thresholdConfig] hysteresis bounds.
 */
class RoiBlobSampler(
    @Volatile var thresholdConfig: ThresholdConfig = ThresholdConfig(),
    @Volatile var autoAdaptive: Boolean = true,
) : BlobSampler {

    private val kernelSampler = RoiKernelSampler()
    private val envelopeTracker = AdaptiveEnvelopeTracker()

    private var slotCount = RoiKernelSampler.DEFAULT_SLOT_COUNT
    private var previousStates = BooleanArray(RoiKernelSampler.DEFAULT_SLOT_COUNT)
    private var rawPeaks = FloatArray(RoiKernelSampler.DEFAULT_SLOT_COUNT)
    private var localBgs = FloatArray(RoiKernelSampler.DEFAULT_SLOT_COUNT)
    private var netSignals = FloatArray(RoiKernelSampler.DEFAULT_SLOT_COUNT)

    /**
     * Optional strip axis direction `(dirX, dirY)` in upright image space supplied by the tracker.
     * When null, inferred from `regions.first() -> regions.last()`.
     */
    @Volatile
    var stripAxisUpright: Pair<Float, Float>? = null

    /**
     * Optional per-slot pre-flash unlit PCB luminance baselines in `[0f, 1f]` supplied by
     * [OpticalStripTracker] on lock. Taking `max(perpBg, pcbBaseline)` ensures a bright white
     * LED strip PCB resting on a dark desk reads `~0` when its LEDs are OFF.
     */
    @Volatile
    var slotOffBaselines: List<Float>? = null

    private fun ensureSlotCount(count: Int) {
        val target = count.coerceAtLeast(1)
        kernelSampler.ensureSlotCount(target)
        envelopeTracker.ensureSlotCount(target)
        if (slotCount == target) return
        slotCount = target
        previousStates = BooleanArray(target)
        rawPeaks = FloatArray(target)
        localBgs = FloatArray(target)
        netSignals = FloatArray(target)
    }

    override fun sample(frame: LuminanceFrame, regions: List<BlobRegion>): FrameBlobSnapshot {
        val adaptive = autoAdaptive
        val config = thresholdConfig
        val count = regions.size
        if (count == 0) {
            return FrameBlobSnapshot(timestampNs = frame.timestampNs, channels = emptyList())
        }
        ensureSlotCount(count)

        val channels = ArrayList<ChannelSample>(count)
        var laneMask = 0

        val (perpX, perpY) = kernelSampler.resolvePerpendicularAxis(frame, regions, stripAxisUpright)
        val pcbBaselines = slotOffBaselines
        val alongScale = if (count >= 2) RoiKernelSampler.MULTI_SLOT_ALONG_AXIS_SCALE else 1.0f
        val hasColor = frame.hasColorPlanes

        for (i in 0 until count) {
            val region = regions[i]
            val localBg: Float
            val effBgR: Float
            val effBgG: Float
            val effBgB: Float
            if (adaptive) {
                val rawPerpBg = if (hasColor) {
                    kernelSampler.samplePerpendicularBackgroundRgb(frame, region, perpX, perpY, i)
                } else {
                    val bg = kernelSampler.samplePerpendicularBackground(frame, region, perpX, perpY)
                    kernelSampler.recordMonochromePerpBackground(i, bg)
                    bg
                }
                val effectivePerpBg = envelopeTracker.clampPerpBg(i, rawPerpBg)
                effBgR = envelopeTracker.clampPerpBgR(i, kernelSampler.rawPerpBgR[i])
                effBgG = envelopeTracker.clampPerpBgG(i, kernelSampler.rawPerpBgG[i])
                effBgB = envelopeTracker.clampPerpBgB(i, kernelSampler.rawPerpBgB[i])
                val pcbBg = if (pcbBaselines != null && i < pcbBaselines.size) pcbBaselines[i] else 0f
                localBg = max(effectivePerpBg, pcbBg)
            } else {
                kernelSampler.clearPerpBackground(i)
                effBgR = 0f
                effBgG = 0f
                effBgB = 0f
                localBg = 0f
            }

            val net: Float
            val rawPeak: Float
            if (adaptive) {
                if (hasColor) {
                    net = kernelSampler.sampleRegionAdaptiveCoreNetRgb(
                        frame = frame,
                        region = region,
                        slotIdx = i,
                        bgByte = (localBg * 255f).toInt(),
                        bgR = effBgR,
                        bgG = effBgG,
                        bgB = effBgB,
                        perpX = perpX,
                        perpY = perpY,
                        alongScale = alongScale,
                    )
                    rawPeak = (localBg + net).coerceIn(0f, 1f)
                } else {
                    net = kernelSampler.sampleRegionAdaptiveCoreNet(
                        frame = frame,
                        region = region,
                        slotIdx = i,
                        bgByte = (localBg * 255f).toInt(),
                        perpX = perpX,
                        perpY = perpY,
                        alongScale = alongScale,
                    )
                    rawPeak = (localBg + net).coerceIn(0f, 1f)
                    kernelSampler.setMonochromeColorChannels(i, rawPeak, net)
                }
            } else {
                if (hasColor) {
                    rawPeak = kernelSampler.sampleRegionCoreMeanRgb(frame, region, i)
                    net = rawPeak
                } else {
                    rawPeak = kernelSampler.sampleRegionCoreMean(frame, region)
                    net = rawPeak
                    kernelSampler.setMonochromeColorChannels(i, rawPeak, net)
                }
            }
            rawPeaks[i] = rawPeak
            localBgs[i] = localBg
            netSignals[i] = net
        }

        if (adaptive) {
            envelopeTracker.updateContinuousEnvelopes(count, netSignals)
        }

        for (i in 0 until count) {
            val region = regions[i]
            val rawPeak = rawPeaks[i]
            val localBg = localBgs[i]
            val signal = netSignals[i]

            val (lowThr, highThr) = if (adaptive) {
                envelopeTracker.computeAdaptiveThresholds(i)
            } else {
                config.lowThreshold to config.highThreshold
            }
            envelopeTracker.recordThreshold(i, (lowThr + highThr) * 0.5f)

            val prevHigh = previousStates[i]
            val isHigh = when {
                signal >= highThr -> true
                signal <= lowThr -> false
                else -> prevHigh
            }
            previousStates[i] = isHigh

            if (isHigh && region.laneIndex in 0..30) {
                laneMask = laneMask or (1 shl region.laneIndex)
            }

            channels.add(
                ChannelSample(
                    role = region.role,
                    luminance = signal,
                    isHigh = isHigh,
                    rawLuminance = rawPeak,
                    backgroundLuminance = localBg,
                    laneIndex = region.laneIndex,
                    red = kernelSampler.netReds[i],
                    green = kernelSampler.netGreens[i],
                    blue = kernelSampler.netBlues[i],
                    rawRed = kernelSampler.rawReds[i],
                    rawGreen = kernelSampler.rawGreens[i],
                    rawBlue = kernelSampler.rawBlues[i],
                ),
            )
        }

        return FrameBlobSnapshot(
            timestampNs = frame.timestampNs,
            channels = channels,
            laneMask = laneMask,
            clockHigh = false,
            rawNibble = laneMask,
        )
    }

    /**
     * Strongly anchors per-slot and global ON/OFF levels from global-brightness discovery cells
     * (all `N` blobs simultaneously HIGH or LOW) and the 100 ms LOW handover.
     */
    fun calibrateFromDiscovery(isAllOn: Boolean, snapshot: FrameBlobSnapshot) {
        if (!autoAdaptive || snapshot.channels.isEmpty()) return
        ensureSlotCount(snapshot.channels.size)
        envelopeTracker.calibrateFromDiscovery(
            isAllOn = isAllOn,
            snapshot = snapshot,
            kernelSampler = kernelSampler,
        )
    }

    fun adaptiveTelemetry(): AdaptiveBrightnessTelemetry =
        envelopeTracker.adaptiveTelemetry(autoAdaptive)

    override fun reset() {
        previousStates.fill(false)
        kernelSampler.reset()
        envelopeTracker.reset()
    }
}
