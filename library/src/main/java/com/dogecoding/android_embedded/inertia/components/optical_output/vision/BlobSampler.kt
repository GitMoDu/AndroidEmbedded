package com.dogecoding.android_embedded.inertia.components.optical_output.vision

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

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

    private var slotCount = DEFAULT_SLOT_COUNT
    private var previousStates = BooleanArray(DEFAULT_SLOT_COUNT)

    // Per-slot adaptive ON/OFF envelopes (in background-subtracted net contrast space [0, 1])
    private var slotOff = FloatArray(DEFAULT_SLOT_COUNT) { 0.02f }
    private var slotOn = FloatArray(DEFAULT_SLOT_COUNT) { 0f }
    private var slotHasOn = BooleanArray(DEFAULT_SLOT_COUNT)
    private var slotHasOff = BooleanArray(DEFAULT_SLOT_COUNT)

    // Global adaptive ON/OFF reference across the strip (supports both OFF=0 and non-zero LOW pedestal)
    private var globalOff = 0.02f
    private var globalOn = 0f
    private var hasGlobalOff = false
    private var hasGlobalCalibration = false

    // Scratch buffers for zero-allocation per-frame sampling
    private var rawPeaks = FloatArray(DEFAULT_SLOT_COUNT)
    private var localBgs = FloatArray(DEFAULT_SLOT_COUNT)
    private var netSignals = FloatArray(DEFAULT_SLOT_COUNT)
    private var rawReds = FloatArray(DEFAULT_SLOT_COUNT)
    private var rawGreens = FloatArray(DEFAULT_SLOT_COUNT)
    private var rawBlues = FloatArray(DEFAULT_SLOT_COUNT)
    private var netReds = FloatArray(DEFAULT_SLOT_COUNT)
    private var netGreens = FloatArray(DEFAULT_SLOT_COUNT)
    private var netBlues = FloatArray(DEFAULT_SLOT_COUNT)
    private var lastThresholds = FloatArray(DEFAULT_SLOT_COUNT) { DEFAULT_ADAPTIVE_MIDPOINT }
    private val gridSamples = IntArray((2 * GRID_STEPS + 1) * (2 * GRID_STEPS + 1))
    private val gridRgbSamples = IntArray((2 * GRID_STEPS + 1) * (2 * GRID_STEPS + 1))

    /**
     * Optional strip axis direction `(dirX, dirY)` in upright image space supplied by the tracker.
     * When null, inferred from `regions.first() -> regions.last()`.
     */
    @Volatile
    var stripAxisUpright: Pair<Float, Float>? = null

    // Per-slot LOW-phase perpendicular background ceiling so glowing diffuser halos / wall wash
    // during HIGH frames cannot raise perpBg and self-cancel optical contrast.
    private var rawPerpBgs = FloatArray(DEFAULT_SLOT_COUNT)
    private var rawPerpBgR = FloatArray(DEFAULT_SLOT_COUNT)
    private var rawPerpBgG = FloatArray(DEFAULT_SLOT_COUNT)
    private var rawPerpBgB = FloatArray(DEFAULT_SLOT_COUNT)
    private var slotLowPerpBg = FloatArray(DEFAULT_SLOT_COUNT)
    private var slotLowPerpBgR = FloatArray(DEFAULT_SLOT_COUNT)
    private var slotLowPerpBgG = FloatArray(DEFAULT_SLOT_COUNT)
    private var slotLowPerpBgB = FloatArray(DEFAULT_SLOT_COUNT)
    private var slotHasLowPerpBg = BooleanArray(DEFAULT_SLOT_COUNT)
    // Calibrated ON-state core-area fill fraction per slot [ADAPTIVE_MIN_CORE_AREA_FRAC .. 1.0].
    // Tiny point LEDs settle near ~0.12-0.30 (avoiding background dilution), while wide flat-top
    // square tiles settle near ~1.0 so rolling-shutter partial frames scale linearly (~0.5 at 50%)
    // instead of cherry-picking a tiny lit slice and reporting 100% full brightness.
    private var slotRefCoreFrac = FloatArray(DEFAULT_SLOT_COUNT) { ADAPTIVE_MIN_CORE_AREA_FRAC }

    /**
     * Optional per-slot pre-flash unlit PCB luminance baselines in `[0f, 1f]` supplied by
     * [OpticalStripTracker] on lock. Taking `max(perpBg, pcbBaseline)` ensures a bright white
     * LED strip PCB resting on a dark desk reads `~0` when its LEDs are OFF.
     */
    @Volatile
    var slotOffBaselines: List<Float>? = null

    private fun ensureSlotCount(count: Int) {
        val target = count.coerceAtLeast(1)
        if (slotCount == target) return
        slotCount = target
        previousStates = BooleanArray(target)
        slotOff = FloatArray(target) { 0.02f }
        slotOn = FloatArray(target) { 0f }
        slotHasOn = BooleanArray(target)
        slotHasOff = BooleanArray(target)
        rawPeaks = FloatArray(target)
        localBgs = FloatArray(target)
        netSignals = FloatArray(target)
        rawReds = FloatArray(target)
        rawGreens = FloatArray(target)
        rawBlues = FloatArray(target)
        netReds = FloatArray(target)
        netGreens = FloatArray(target)
        netBlues = FloatArray(target)
        lastThresholds = FloatArray(target) { DEFAULT_ADAPTIVE_MIDPOINT }
        rawPerpBgs = FloatArray(target)
        rawPerpBgR = FloatArray(target)
        rawPerpBgG = FloatArray(target)
        rawPerpBgB = FloatArray(target)
        slotLowPerpBg = FloatArray(target)
        slotLowPerpBgR = FloatArray(target)
        slotLowPerpBgG = FloatArray(target)
        slotLowPerpBgB = FloatArray(target)
        slotHasLowPerpBg = BooleanArray(target)
        slotRefCoreFrac = FloatArray(target) { ADAPTIVE_MIN_CORE_AREA_FRAC }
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

        // Determine perpendicular unit vector in upright image space for local dark-ring reference.
        val (perpX, perpY) = resolvePerpendicularAxis(frame, regions)
        val pcbBaselines = slotOffBaselines
        val alongScale = if (count >= 2) MULTI_SLOT_ALONG_AXIS_SCALE else 1.0f
        val hasColor = frame.hasColorPlanes

        for (i in 0 until count) {
            val region = regions[i]
            val localBg: Float
            val effBgR: Float
            val effBgG: Float
            val effBgB: Float
            if (adaptive) {
                val rawPerpBg = if (hasColor) {
                    samplePerpendicularBackgroundRgb(frame, region, perpX, perpY, i)
                } else {
                    val bg = samplePerpendicularBackground(frame, region, perpX, perpY)
                    rawPerpBgR[i] = bg
                    rawPerpBgG[i] = bg
                    rawPerpBgB[i] = bg
                    bg
                }
                rawPerpBgs[i] = rawPerpBg
                val effectivePerpBg = if (slotHasLowPerpBg[i]) {
                    min(rawPerpBg, slotLowPerpBg[i])
                } else {
                    rawPerpBg
                }
                effBgR = if (slotHasLowPerpBg[i]) min(rawPerpBgR[i], slotLowPerpBgR[i]) else rawPerpBgR[i]
                effBgG = if (slotHasLowPerpBg[i]) min(rawPerpBgG[i], slotLowPerpBgG[i]) else rawPerpBgG[i]
                effBgB = if (slotHasLowPerpBg[i]) min(rawPerpBgB[i], slotLowPerpBgB[i]) else rawPerpBgB[i]
                val pcbBg = if (pcbBaselines != null && i < pcbBaselines.size) pcbBaselines[i] else 0f
                localBg = max(effectivePerpBg, pcbBg)
            } else {
                rawPerpBgs[i] = 0f
                rawPerpBgR[i] = 0f
                rawPerpBgG[i] = 0f
                rawPerpBgB[i] = 0f
                effBgR = 0f
                effBgG = 0f
                effBgB = 0f
                localBg = 0f
            }
            val net: Float
            val rawPeak: Float
            if (adaptive) {
                if (hasColor) {
                    net = sampleRegionAdaptiveCoreNetRgb(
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
                    net = sampleRegionAdaptiveCoreNet(
                        frame = frame,
                        region = region,
                        slotIdx = i,
                        bgByte = (localBg * 255f).toInt(),
                        perpX = perpX,
                        perpY = perpY,
                        alongScale = alongScale,
                    )
                    rawPeak = (localBg + net).coerceIn(0f, 1f)
                    rawReds[i] = rawPeak
                    rawGreens[i] = rawPeak
                    rawBlues[i] = rawPeak
                    netReds[i] = net
                    netGreens[i] = net
                    netBlues[i] = net
                }
            } else {
                if (hasColor) {
                    rawPeak = sampleRegionCoreMeanRgb(frame, region, i)
                    net = rawPeak
                } else {
                    rawPeak = sampleRegionCoreMean(frame, region)
                    net = rawPeak
                    rawReds[i] = rawPeak
                    rawGreens[i] = rawPeak
                    rawBlues[i] = rawPeak
                    netReds[i] = net
                    netGreens[i] = net
                    netBlues[i] = net
                }
            }
            rawPeaks[i] = rawPeak
            localBgs[i] = localBg
            netSignals[i] = net
        }

        if (adaptive) {
            updateContinuousEnvelopes(count)
        }

        for (i in 0 until count) {
            val region = regions[i]
            val rawPeak = rawPeaks[i]
            val localBg = localBgs[i]
            val signal = netSignals[i]

            val (lowThr, highThr) = if (adaptive) {
                computeAdaptiveThresholds(i)
            } else {
                config.lowThreshold to config.highThreshold
            }
            lastThresholds[i] = (lowThr + highThr) * 0.5f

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
                    red = netReds[i],
                    green = netGreens[i],
                    blue = netBlues[i],
                    rawRed = rawReds[i],
                    rawGreen = rawGreens[i],
                    rawBlue = rawBlues[i],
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
        val count = snapshot.channels.size
        if (!autoAdaptive || count == 0) return
        ensureSlotCount(count)
        val vals = FloatArray(count) { snapshot.channels[it].luminance }
        val med = median(vals)

        if (isAllOn) {
            if (med < MIN_VALID_CONTRAST) return
            if (hasGlobalOff && med < globalOff + MIN_VALID_CONTRAST * 0.6f) return
            globalOn = if (hasGlobalCalibration) globalOn * 0.60f + med * 0.40f else med
            hasGlobalCalibration = true
            for (i in 0 until count) {
                val v = vals[i]
                if (v >= MIN_VALID_CONTRAST * 0.6f) {
                    slotOn[i] = if (slotHasOn[i]) slotOn[i] * 0.60f + v * 0.40f else v
                    slotHasOn[i] = true
                }
            }
        } else {
            globalOff = if (hasGlobalOff) globalOff * 0.45f + med * 0.55f else med
            hasGlobalOff = true
            for (i in 0 until count) {
                val v = vals[i]
                slotOff[i] = if (slotHasOff[i]) slotOff[i] * 0.45f + v * 0.55f else v
                slotHasOff[i] = true
                val bg = max(rawPerpBgs[i], snapshot.channels[i].backgroundLuminance)
                if (slotHasLowPerpBg[i]) {
                    slotLowPerpBg[i] = slotLowPerpBg[i] * 0.45f + bg * 0.55f
                    slotLowPerpBgR[i] = slotLowPerpBgR[i] * 0.45f + rawPerpBgR[i] * 0.55f
                    slotLowPerpBgG[i] = slotLowPerpBgG[i] * 0.45f + rawPerpBgG[i] * 0.55f
                    slotLowPerpBgB[i] = slotLowPerpBgB[i] * 0.45f + rawPerpBgB[i] * 0.55f
                } else {
                    slotLowPerpBg[i] = bg
                    slotLowPerpBgR[i] = rawPerpBgR[i]
                    slotLowPerpBgG[i] = rawPerpBgG[i]
                    slotLowPerpBgB[i] = rawPerpBgB[i]
                }
                slotHasLowPerpBg[i] = true
            }
        }
    }

    fun adaptiveTelemetry(): AdaptiveBrightnessTelemetry = AdaptiveBrightnessTelemetry(
        enabled = autoAdaptive,
        calibrated = hasGlobalCalibration && (globalOn - globalOff) >= MIN_VALID_CONTRAST,
        globalOff = globalOff,
        globalOn = globalOn,
        effectiveThreshold = median(lastThresholds),
        perSlotThresholds = lastThresholds.toList(),
    )

    override fun reset() {
        previousStates.fill(false)
        slotOff.fill(0.02f)
        slotOn.fill(0f)
        slotHasOn.fill(false)
        slotHasOff.fill(false)
        rawPerpBgs.fill(0f)
        rawPerpBgR.fill(0f)
        rawPerpBgG.fill(0f)
        rawPerpBgB.fill(0f)
        slotLowPerpBg.fill(0f)
        slotLowPerpBgR.fill(0f)
        slotLowPerpBgG.fill(0f)
        slotLowPerpBgB.fill(0f)
        slotHasLowPerpBg.fill(false)
        slotRefCoreFrac.fill(ADAPTIVE_MIN_CORE_AREA_FRAC)
        globalOff = 0.02f
        globalOn = 0f
        hasGlobalOff = false
        hasGlobalCalibration = false
        lastThresholds.fill(DEFAULT_ADAPTIVE_MIDPOINT)
    }

    private fun updateContinuousEnvelopes(count: Int) {
        var frameMin = 1f
        var frameMax = 0f
        var brightCount = 0
        var brightSum = 0f

        for (i in 0 until count) {
            val s = netSignals[i]
            if (s < frameMin) frameMin = s
            if (s > frameMax) frameMax = s
        }

        if (!hasGlobalOff) {
            globalOff = frameMin
            hasGlobalOff = true
        }

        val onFloor = max(MIN_VALID_CONTRAST, globalOff + MIN_VALID_CONTRAST)
        for (i in 0 until count) {
            val s = netSignals[i]
            if (s >= onFloor) {
                brightCount++
                brightSum += s
            }
        }

        if (brightCount > 0) {
            val frameLitLevel = brightSum / brightCount
            if (!hasGlobalCalibration || frameLitLevel > globalOn) {
                globalOn = if (!hasGlobalCalibration) frameLitLevel else globalOn * 0.55f + frameLitLevel * 0.45f
                hasGlobalCalibration = true
            } else {
                globalOn = max(onFloor, globalOn * 0.996f + frameLitLevel * 0.004f)
            }
        }

        val offGate = if (hasGlobalCalibration && globalOn > globalOff + MIN_VALID_CONTRAST) {
            globalOff + (globalOn - globalOff) * 0.42f
        } else {
            frameMin + 0.01f
        }
        if (frameMin <= offGate) {
            val alpha = if (frameMin < globalOff) 0.25f else 0.10f
            globalOff = globalOff * (1f - alpha) + frameMin * alpha
        }

        for (i in 0 until count) {
            val s = netSignals[i]
            val slotFloor = if (slotHasOff[i]) slotOff[i] else globalOff
            val slotRefHigh = if (slotHasOn[i] && slotOn[i] > slotFloor + MIN_VALID_CONTRAST) {
                slotFloor + (slotOn[i] - slotFloor) * 0.58f
            } else {
                max(MIN_VALID_CONTRAST, slotFloor + MIN_VALID_CONTRAST)
            }
            val slotRefLow = if (slotHasOn[i] && slotOn[i] > slotFloor + MIN_VALID_CONTRAST) {
                slotFloor + (slotOn[i] - slotFloor) * 0.40f
            } else {
                offGate
            }

            if (s >= slotRefHigh && s >= MIN_VALID_CONTRAST) {
                slotOn[i] = if (!slotHasOn[i] || s > slotOn[i]) {
                    if (!slotHasOn[i]) s else slotOn[i] * 0.50f + s * 0.50f
                } else {
                    slotOn[i] * 0.92f + s * 0.08f
                }
                slotHasOn[i] = true
            } else if (s <= slotRefLow) {
                slotOff[i] = if (slotHasOff[i]) slotOff[i] * 0.85f + s * 0.15f else s
                slotHasOff[i] = true
            }
        }
    }

    private fun computeAdaptiveThresholds(slotIdx: Int): Pair<Float, Float> {
        val gSpan = globalOn - globalOff
        val hasSlot = slotHasOn[slotIdx] && (slotOn[slotIdx] - slotOff[slotIdx]) >= MIN_VALID_CONTRAST * 0.8f
        if (!hasGlobalCalibration && !hasSlot) {
            return (DEFAULT_ADAPTIVE_MIDPOINT - 0.045f) to (DEFAULT_ADAPTIVE_MIDPOINT + 0.045f)
        }

        val effOff = if (slotHasOff[slotIdx]) {
            slotOff[slotIdx] * 0.85f + globalOff * 0.15f
        } else {
            globalOff
        }
        val effOn = when {
            hasSlot && hasGlobalCalibration && gSpan >= MIN_VALID_CONTRAST -> {
                val blended = slotOn[slotIdx] * 0.85f + globalOn * 0.15f
                min(blended, slotOn[slotIdx] * 1.05f)
            }
            hasSlot -> slotOn[slotIdx]
            else -> globalOn
        }

        val span = (effOn - effOff).coerceAtLeast(MIN_VALID_CONTRAST)
        val mid = (effOff + span * 0.48f).coerceAtLeast(MIN_NOISE_FLOOR)
        val halfBand = (span * 0.14f).coerceIn(0.022f, 0.085f)
        val highThr = min(mid + halfBand, effOff + span * 0.72f).coerceAtMost(0.95f)
        val lowThr = min(mid - halfBand, highThr - 0.02f).coerceAtLeast(0.025f)
        return lowThr to highThr
    }

    private fun resolvePerpendicularAxis(
        frame: LuminanceFrame,
        regions: List<BlobRegion>,
    ): Pair<Float, Float> {
        stripAxisUpright?.let { (dx, dy) ->
            return -dy to dx
        }
        if (regions.size >= 2) {
            val (fx0, fy0) = frame.viewportToUprightNormalized(regions.first().center.x, regions.first().center.y)
            val (fx1, fy1) = frame.viewportToUprightNormalized(regions.last().center.x, regions.last().center.y)
            val vx = (fx1 - fx0) * frame.uprightWidth
            val vy = (fy1 - fy0) * frame.uprightHeight
            val len = hypot(vx.toDouble(), vy.toDouble()).toFloat()
            if (len > 1f) {
                val dx = vx / len
                val dy = vy / len
                return -dy to dx
            }
        }
        return 0f to 1f
    }

    private fun samplePerpendicularBackground(
        frame: LuminanceFrame,
        region: BlobRegion,
        perpX: Float,
        perpY: Float,
    ): Float {
        val (cxNorm, cyNorm) = frame.viewportToUprightNormalized(region.center.x, region.center.y)
        val (rxNorm, ryNorm) = frame.viewportRadiusToUprightRadii(region.radius)
        val cx = cxNorm * (frame.uprightWidth - 1)
        val cy = cyNorm * (frame.uprightHeight - 1)
        val radiusPx = max(rxNorm * frame.uprightWidth, ryNorm * frame.uprightHeight).coerceAtLeast(3f)

        val d1 = radiusPx * 1.65f
        val d2 = radiusPx * 2.45f
        val d3 = radiusPx * 3.35f

        var min1 = 255
        var min2 = 255
        var min3 = 255

        fun observeBg(v: Int) {
            if (v <= min1) {
                min3 = min2
                min2 = min1
                min1 = v
            } else if (v <= min2) {
                min3 = min2
                min2 = v
            } else if (v < min3) {
                min3 = v
            }
        }

        observeBg(frame.sampleUprightPixel((cx + perpX * d1).toInt(), (cy + perpY * d1).toInt()))
        observeBg(frame.sampleUprightPixel((cx - perpX * d1).toInt(), (cy - perpY * d1).toInt()))
        observeBg(frame.sampleUprightPixel((cx + perpX * d2).toInt(), (cy + perpY * d2).toInt()))
        observeBg(frame.sampleUprightPixel((cx - perpX * d2).toInt(), (cy - perpY * d2).toInt()))
        observeBg(frame.sampleUprightPixel((cx + perpX * d3).toInt(), (cy + perpY * d3).toInt()))
        observeBg(frame.sampleUprightPixel((cx - perpX * d3).toInt(), (cy - perpY * d3).toInt()))

        return ((min1 + min2 + min3) / 3f) / 255f
    }

    private fun sampleRegionCoreMean(
        frame: LuminanceFrame,
        region: BlobRegion,
    ): Float {
        val (cx, cy) = frame.viewportToUprightNormalized(region.center.x, region.center.y)
        val (rx, ry) = frame.viewportRadiusToUprightRadii(region.radius)

        var count = 0
        var minVal = 255
        var peak = 0

        val invSteps = 1f / GRID_STEPS
        for (iy in -GRID_STEPS..GRID_STEPS) {
            val nyOffset = iy * invSteps
            val nyOffsetSq = nyOffset * nyOffset
            val sampleY = cy + nyOffset * ry
            for (ix in -GRID_STEPS..GRID_STEPS) {
                val nxOffset = ix * invSteps
                if (nxOffset * nxOffset + nyOffsetSq > 1.0f) continue
                val v = frame.sampleNormalizedUpright(cx + nxOffset * rx, sampleY)
                gridSamples[count++] = v
                if (v < minVal) minVal = v
                if (v > peak) peak = v
            }
        }
        if (count == 0 || peak == 0) return 0f
        if (peak <= minVal) return peak / 255f

        val coreFloor = minVal + ((peak - minVal) * CORE_MEAN_FLOOR_FRAC).toInt()
        var sum = 0
        var coreCount = 0
        for (i in 0 until count) {
            val v = gridSamples[i]
            if (v >= coreFloor) {
                sum += v
                coreCount++
            }
        }
        return if (coreCount > 0) (sum.toFloat() / coreCount) / 255f else peak / 255f
    }

    private fun sampleRegionAdaptiveCoreNet(
        frame: LuminanceFrame,
        region: BlobRegion,
        slotIdx: Int,
        bgByte: Int = 0,
        perpX: Float = 0f,
        perpY: Float = 1f,
        alongScale: Float = 1.0f,
    ): Float {
        val (cx, cy) = frame.viewportToUprightNormalized(region.center.x, region.center.y)
        val (rx, ry) = frame.viewportRadiusToUprightRadii(region.radius)

        var count = 0
        var minVal = 255
        var peak = 0

        val invSteps = 1f / GRID_STEPS
        if (alongScale >= 0.99f) {
            for (iy in -GRID_STEPS..GRID_STEPS) {
                val nyOffset = iy * invSteps
                val nyOffsetSq = nyOffset * nyOffset
                val sampleY = cy + nyOffset * ry
                for (ix in -GRID_STEPS..GRID_STEPS) {
                    val nxOffset = ix * invSteps
                    if (nxOffset * nxOffset + nyOffsetSq > 1.0f) continue
                    val v = frame.sampleNormalizedUpright(cx + nxOffset * rx, sampleY)
                    gridSamples[count++] = v
                    if (v < minVal) minVal = v
                    if (v > peak) peak = v
                }
            }
        } else {
            val maxW = (frame.uprightWidth - 1).coerceAtLeast(1)
            val maxH = (frame.uprightHeight - 1).coerceAtLeast(1)
            val cxPx = cx * maxW
            val cyPx = cy * maxH
            val radiusPx = max(rx * maxW, ry * maxH).coerceAtLeast(2f)
            val axisX = perpY
            val axisY = -perpX
            for (iy in -GRID_STEPS..GRID_STEPS) {
                val nyOffset = iy * invSteps
                val nyOffsetSq = nyOffset * nyOffset
                val perpPx = nyOffset * radiusPx
                for (ix in -GRID_STEPS..GRID_STEPS) {
                    val nxOffset = ix * invSteps
                    if (nxOffset * nxOffset + nyOffsetSq > 1.0f) continue
                    val alongPx = nxOffset * alongScale * radiusPx
                    val sx = (cxPx + axisX * alongPx + perpX * perpPx).toInt()
                    val sy = (cyPx + axisY * alongPx + perpY * perpPx).toInt()
                    val v = frame.sampleUprightPixel(sx, sy)
                    gridSamples[count++] = v
                    if (v < minVal) minVal = v
                    if (v > peak) peak = v
                }
            }
        }
        if (count == 0 || peak == 0) return 0f
        val bgFloor = bgByte.coerceIn(0, 255)
        if (peak <= bgFloor) return 0f

        val coreBase = if (peak - minVal < ((peak - bgFloor) * 0.25f).toInt()) {
            // Entire ROI lies inside a flat-top emitter plateau (e.g. close-up square tile):
            // anchor coreFloor to bgFloor so sensor noise across the flat top doesn't shrink coreCount.
            bgFloor
        } else {
            max(minVal, bgFloor)
        }
        val coreFloor = if (peak > coreBase) {
            coreBase + ((peak - coreBase) * CORE_MEAN_FLOOR_FRAC).toInt()
        } else {
            peak
        }
        val haloFloor = if (peak > coreBase) {
            coreBase + ((peak - coreBase) * ADAPTIVE_HALO_FLOOR_FRAC).toInt()
        } else {
            peak
        }
        var netSum = 0
        var coreCount = 0
        for (i in 0 until count) {
            val v = gridSamples[i]
            if (v >= haloFloor) {
                netSum += (v - bgFloor)
                if (v >= coreFloor) {
                    coreCount++
                }
            }
        }
        if (coreCount == 0) return 0f
        val effectiveMinCoreFrac = updateAndResolveMinCoreFrac(slotIdx, coreCount, count, peak - bgFloor)
        val minCoreCount = max(1, (count * effectiveMinCoreFrac).toInt())
        val denom = max(coreCount, minCoreCount)
        return (netSum.toFloat() / (denom * 255f)).coerceIn(0f, 1f)
    }

    private fun updateAndResolveMinCoreFrac(
        slotIdx: Int,
        coreCount: Int,
        totalCount: Int,
        peakNetByte: Int,
    ): Float {
        val coreFrac = coreCount.toFloat() / totalCount.toFloat()
        if (peakNetByte >= 28) {
            val curRef = slotRefCoreFrac[slotIdx]
            if (coreFrac > curRef) {
                val attacked = curRef * 0.25f + coreFrac * 0.75f
                slotRefCoreFrac[slotIdx] = if (coreFrac >= 0.85f) {
                    max(attacked, coreFrac * 0.96f)
                } else {
                    attacked
                }
            } else if (coreFrac >= curRef * 0.70f) {
                slotRefCoreFrac[slotIdx] = curRef * 0.96f + coreFrac * 0.04f
            } else {
                // Very slow decay so transient rolling-shutter partial frames never drag down a
                // flat-top tile's calibrated fill area, while sustained zoom-out still adapts.
                slotRefCoreFrac[slotIdx] = curRef * 0.992f + coreFrac * 0.008f
            }
        }
        return max(ADAPTIVE_MIN_CORE_AREA_FRAC, slotRefCoreFrac[slotIdx] * 0.95f)
    }

    private fun samplePerpendicularBackgroundRgb(
        frame: LuminanceFrame,
        region: BlobRegion,
        perpX: Float,
        perpY: Float,
        slotIdx: Int,
    ): Float {
        val (cxNorm, cyNorm) = frame.viewportToUprightNormalized(region.center.x, region.center.y)
        val (rxNorm, ryNorm) = frame.viewportRadiusToUprightRadii(region.radius)
        val cx = cxNorm * (frame.uprightWidth - 1)
        val cy = cyNorm * (frame.uprightHeight - 1)
        val radiusPx = max(rxNorm * frame.uprightWidth, ryNorm * frame.uprightHeight).coerceAtLeast(3f)

        val d1 = radiusPx * 1.65f
        val d2 = radiusPx * 2.45f
        val d3 = radiusPx * 3.35f

        var minPeak1 = 256
        var minPeak2 = 256
        var minPeak3 = 256
        var rgb1 = 0
        var rgb2 = 0
        var rgb3 = 0

        fun observeRgb(rgb: Int) {
            val r = (rgb ushr 16) and 0xFF
            val g = (rgb ushr 8) and 0xFF
            val b = rgb and 0xFF
            val peak = max(r, max(g, b))
            if (peak <= minPeak1) {
                minPeak3 = minPeak2; rgb3 = rgb2
                minPeak2 = minPeak1; rgb2 = rgb1
                minPeak1 = peak; rgb1 = rgb
            } else if (peak <= minPeak2) {
                minPeak3 = minPeak2; rgb3 = rgb2
                minPeak2 = peak; rgb2 = rgb
            } else if (peak < minPeak3) {
                minPeak3 = peak; rgb3 = rgb
            }
        }

        observeRgb(frame.sampleUprightRgb((cx + perpX * d1).toInt(), (cy + perpY * d1).toInt()))
        observeRgb(frame.sampleUprightRgb((cx - perpX * d1).toInt(), (cy - perpY * d1).toInt()))
        observeRgb(frame.sampleUprightRgb((cx + perpX * d2).toInt(), (cy + perpY * d2).toInt()))
        observeRgb(frame.sampleUprightRgb((cx - perpX * d2).toInt(), (cy - perpY * d2).toInt()))
        observeRgb(frame.sampleUprightRgb((cx + perpX * d3).toInt(), (cy + perpY * d3).toInt()))
        observeRgb(frame.sampleUprightRgb((cx - perpX * d3).toInt(), (cy - perpY * d3).toInt()))

        val inv = 1f / (3f * 255f)
        val bgR = (((rgb1 ushr 16) and 0xFF) + ((rgb2 ushr 16) and 0xFF) + ((rgb3 ushr 16) and 0xFF)) * inv
        val bgG = (((rgb1 ushr 8) and 0xFF) + ((rgb2 ushr 8) and 0xFF) + ((rgb3 ushr 8) and 0xFF)) * inv
        val bgB = ((rgb1 and 0xFF) + (rgb2 and 0xFF) + (rgb3 and 0xFF)) * inv
        rawPerpBgR[slotIdx] = bgR
        rawPerpBgG[slotIdx] = bgG
        rawPerpBgB[slotIdx] = bgB
        return ((minPeak1 + minPeak2 + minPeak3) * inv).coerceIn(0f, 1f)
    }

    private fun sampleRegionCoreMeanRgb(
        frame: LuminanceFrame,
        region: BlobRegion,
        slotIdx: Int,
    ): Float {
        val (cx, cy) = frame.viewportToUprightNormalized(region.center.x, region.center.y)
        val (rx, ry) = frame.viewportRadiusToUprightRadii(region.radius)

        var count = 0
        var minVal = 255
        var peak = 0

        val invSteps = 1f / GRID_STEPS
        for (iy in -GRID_STEPS..GRID_STEPS) {
            val nyOffset = iy * invSteps
            val nyOffsetSq = nyOffset * nyOffset
            val sampleY = cy + nyOffset * ry
            for (ix in -GRID_STEPS..GRID_STEPS) {
                val nxOffset = ix * invSteps
                if (nxOffset * nxOffset + nyOffsetSq > 1.0f) continue
                val rgb = frame.sampleNormalizedUprightRgb(cx + nxOffset * rx, sampleY)
                val r = (rgb ushr 16) and 0xFF
                val g = (rgb ushr 8) and 0xFF
                val b = rgb and 0xFF
                val v = max(r, max(g, b))
                gridRgbSamples[count] = rgb
                gridSamples[count] = v
                count++
                if (v < minVal) minVal = v
                if (v > peak) peak = v
            }
        }
        if (count == 0 || peak == 0) {
            rawReds[slotIdx] = 0f; rawGreens[slotIdx] = 0f; rawBlues[slotIdx] = 0f
            netReds[slotIdx] = 0f; netGreens[slotIdx] = 0f; netBlues[slotIdx] = 0f
            return 0f
        }
        val coreFloor = if (peak > minVal) {
            minVal + ((peak - minVal) * CORE_MEAN_FLOOR_FRAC).toInt()
        } else {
            minVal
        }
        var sumV = 0
        var sumR = 0
        var sumG = 0
        var sumB = 0
        var coreCount = 0
        for (i in 0 until count) {
            val v = gridSamples[i]
            if (v >= coreFloor) {
                val rgb = gridRgbSamples[i]
                sumV += v
                sumR += (rgb ushr 16) and 0xFF
                sumG += (rgb ushr 8) and 0xFF
                sumB += rgb and 0xFF
                coreCount++
            }
        }
        if (coreCount == 0) {
            val f = peak / 255f
            rawReds[slotIdx] = f; rawGreens[slotIdx] = f; rawBlues[slotIdx] = f
            netReds[slotIdx] = f; netGreens[slotIdx] = f; netBlues[slotIdx] = f
            return f
        }
        val inv = 1f / (coreCount * 255f)
        val rawR = (sumR * inv).coerceIn(0f, 1f)
        val rawG = (sumG * inv).coerceIn(0f, 1f)
        val rawB = (sumB * inv).coerceIn(0f, 1f)
        rawReds[slotIdx] = rawR; rawGreens[slotIdx] = rawG; rawBlues[slotIdx] = rawB
        netReds[slotIdx] = rawR; netGreens[slotIdx] = rawG; netBlues[slotIdx] = rawB
        return (sumV * inv).coerceIn(0f, 1f)
    }

    private fun sampleRegionAdaptiveCoreNetRgb(
        frame: LuminanceFrame,
        region: BlobRegion,
        slotIdx: Int,
        bgByte: Int,
        bgR: Float,
        bgG: Float,
        bgB: Float,
        perpX: Float,
        perpY: Float,
        alongScale: Float,
    ): Float {
        val (cx, cy) = frame.viewportToUprightNormalized(region.center.x, region.center.y)
        val (rx, ry) = frame.viewportRadiusToUprightRadii(region.radius)

        var count = 0
        var minVal = 255
        var peak = 0

        val invSteps = 1f / GRID_STEPS
        if (alongScale >= 0.99f) {
            for (iy in -GRID_STEPS..GRID_STEPS) {
                val nyOffset = iy * invSteps
                val nyOffsetSq = nyOffset * nyOffset
                val sampleY = cy + nyOffset * ry
                for (ix in -GRID_STEPS..GRID_STEPS) {
                    val nxOffset = ix * invSteps
                    if (nxOffset * nxOffset + nyOffsetSq > 1.0f) continue
                    val rgb = frame.sampleNormalizedUprightRgb(cx + nxOffset * rx, sampleY)
                    val r = (rgb ushr 16) and 0xFF
                    val g = (rgb ushr 8) and 0xFF
                    val b = rgb and 0xFF
                    val v = max(r, max(g, b))
                    gridRgbSamples[count] = rgb
                    gridSamples[count] = v
                    count++
                    if (v < minVal) minVal = v
                    if (v > peak) peak = v
                }
            }
        } else {
            val maxW = (frame.uprightWidth - 1).coerceAtLeast(1)
            val maxH = (frame.uprightHeight - 1).coerceAtLeast(1)
            val cxPx = cx * maxW
            val cyPx = cy * maxH
            val radiusPx = max(rx * maxW, ry * maxH).coerceAtLeast(2f)
            val axisX = perpY
            val axisY = -perpX
            for (iy in -GRID_STEPS..GRID_STEPS) {
                val nyOffset = iy * invSteps
                val nyOffsetSq = nyOffset * nyOffset
                val perpPx = nyOffset * radiusPx
                for (ix in -GRID_STEPS..GRID_STEPS) {
                    val nxOffset = ix * invSteps
                    if (nxOffset * nxOffset + nyOffsetSq > 1.0f) continue
                    val alongPx = nxOffset * alongScale * radiusPx
                    val sx = (cxPx + axisX * alongPx + perpX * perpPx).toInt()
                    val sy = (cyPx + axisY * alongPx + perpY * perpPx).toInt()
                    val rgb = frame.sampleUprightRgb(sx, sy)
                    val r = (rgb ushr 16) and 0xFF
                    val g = (rgb ushr 8) and 0xFF
                    val b = rgb and 0xFF
                    val v = max(r, max(g, b))
                    gridRgbSamples[count] = rgb
                    gridSamples[count] = v
                    count++
                    if (v < minVal) minVal = v
                    if (v > peak) peak = v
                }
            }
        }

        if (count == 0) {
            rawReds[slotIdx] = 0f; rawGreens[slotIdx] = 0f; rawBlues[slotIdx] = 0f
            netReds[slotIdx] = 0f; netGreens[slotIdx] = 0f; netBlues[slotIdx] = 0f
            return 0f
        }

        val bgFloor = bgByte.coerceIn(0, 255)
        val isFlatPlateau = peak > bgFloor && (peak - minVal) < ((peak - bgFloor) * 0.25f).toInt()

        var netVal = 0f
        var effectiveMinCoreFrac = max(ADAPTIVE_MIN_CORE_AREA_FRAC, slotRefCoreFrac[slotIdx] * 0.95f)
        if (peak > bgFloor) {
            val coreBase = if (isFlatPlateau) bgFloor else max(minVal, bgFloor)
            val coreFloor = if (peak > coreBase) {
                coreBase + ((peak - coreBase) * CORE_MEAN_FLOOR_FRAC).toInt()
            } else {
                peak
            }
            val haloFloor = if (peak > coreBase) {
                coreBase + ((peak - coreBase) * ADAPTIVE_HALO_FLOOR_FRAC).toInt()
            } else {
                peak
            }
            var netSum = 0
            var coreCount = 0
            for (i in 0 until count) {
                val v = gridSamples[i]
                if (v >= haloFloor) {
                    netSum += (v - bgFloor)
                    if (v >= coreFloor) {
                        coreCount++
                    }
                }
            }
            if (coreCount > 0) {
                effectiveMinCoreFrac = updateAndResolveMinCoreFrac(slotIdx, coreCount, count, peak - bgFloor)
                val minCoreCount = max(1, (count * effectiveMinCoreFrac).toInt())
                val denom = max(coreCount, minCoreCount)
                netVal = (netSum.toFloat() / (denom * 255f)).coerceIn(0f, 1f)
            }
        }

        // Continuous core RGB mean over the brightest pixels of the ROI (no cliff at bgFloor),
        // scaled by the slot's calibrated ON core-area denominator so rolling-shutter splits on
        // flat-top square tiles produce symmetric ~0.5 RGB transitions instead of cherry-picking
        // a tiny lit slice and reporting 100% full color.
        val rgbCoreBase = if (isFlatPlateau) bgFloor else minVal
        val rgbCoreFloor = if (peak > rgbCoreBase) {
            rgbCoreBase + ((peak - rgbCoreBase) * CORE_MEAN_FLOOR_FRAC).toInt()
        } else {
            rgbCoreBase
        }
        var sumR = 0
        var sumG = 0
        var sumB = 0
        var rgbCoreCount = 0
        for (i in 0 until count) {
            if (gridSamples[i] >= rgbCoreFloor) {
                val rgb = gridRgbSamples[i]
                sumR += (rgb ushr 16) and 0xFF
                sumG += (rgb ushr 8) and 0xFF
                sumB += rgb and 0xFF
                rgbCoreCount++
            }
        }
        if (rgbCoreCount > 0) {
            val rgbMinCoreCount = max(1, (count * effectiveMinCoreFrac).toInt())
            val rgbDenom = max(rgbCoreCount, rgbMinCoreCount)
            val missing = rgbDenom - rgbCoreCount
            val bgRByte = (bgR * 255f).toInt().coerceIn(0, 255)
            val bgGByte = (bgG * 255f).toInt().coerceIn(0, 255)
            val bgBByte = (bgB * 255f).toInt().coerceIn(0, 255)
            val inv = 1f / (rgbDenom * 255f)
            val rawR = ((sumR + missing * bgRByte) * inv).coerceIn(0f, 1f)
            val rawG = ((sumG + missing * bgGByte) * inv).coerceIn(0f, 1f)
            val rawB = ((sumB + missing * bgBByte) * inv).coerceIn(0f, 1f)
            rawReds[slotIdx] = rawR
            rawGreens[slotIdx] = rawG
            rawBlues[slotIdx] = rawB
            netReds[slotIdx] = (rawR - bgR).coerceIn(0f, 1f)
            netGreens[slotIdx] = (rawG - bgG).coerceIn(0f, 1f)
            netBlues[slotIdx] = (rawB - bgB).coerceIn(0f, 1f)
        } else {
            rawReds[slotIdx] = 0f; rawGreens[slotIdx] = 0f; rawBlues[slotIdx] = 0f
            netReds[slotIdx] = 0f; netGreens[slotIdx] = 0f; netBlues[slotIdx] = 0f
        }

        return netVal
    }

    private fun median(values: FloatArray): Float {
        if (values.isEmpty()) return 0f
        val copy = values.copyOf()
        copy.sort()
        val mid = copy.size / 2
        return if (copy.size % 2 == 0) {
            (copy[mid - 1] + copy[mid]) * 0.5f
        } else {
            copy[mid]
        }
    }

    companion object {
        private const val DEFAULT_SLOT_COUNT = 4
        private const val GRID_STEPS = 6
        private const val MULTI_SLOT_ALONG_AXIS_SCALE = 0.65f
        private const val CORE_MEAN_FLOOR_FRAC = 0.48f
        private const val ADAPTIVE_HALO_FLOOR_FRAC = 0.15f
        private const val ADAPTIVE_MIN_CORE_AREA_FRAC = 0.08f
        private const val MIN_VALID_CONTRAST = 0.08f
        private const val MIN_NOISE_FLOOR = 0.07f
        private const val DEFAULT_ADAPTIVE_MIDPOINT = 0.16f
    }
}
