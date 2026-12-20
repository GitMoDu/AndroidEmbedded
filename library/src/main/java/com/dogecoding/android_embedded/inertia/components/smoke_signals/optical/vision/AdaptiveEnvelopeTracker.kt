package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision

import kotlin.math.max
import kotlin.math.min

/**
 * Maintains global and per-slot adaptive ON/OFF signal envelopes, LOW-phase perpendicular
 * background ceilings (preventing diffuser halo self-cancellation on HIGH frames), and per-slot
 * adaptive hysteresis thresholds for [RoiBlobSampler].
 */
internal class AdaptiveEnvelopeTracker {
    private var slotCount = RoiKernelSampler.DEFAULT_SLOT_COUNT

    // Per-slot adaptive ON/OFF envelopes (in background-subtracted net contrast space [0, 1])
    private var slotOff = FloatArray(RoiKernelSampler.DEFAULT_SLOT_COUNT) { 0.02f }
    private var slotOn = FloatArray(RoiKernelSampler.DEFAULT_SLOT_COUNT) { 0f }
    private var slotHasOn = BooleanArray(RoiKernelSampler.DEFAULT_SLOT_COUNT)
    private var slotHasOff = BooleanArray(RoiKernelSampler.DEFAULT_SLOT_COUNT)

    // Global adaptive ON/OFF reference across the strip (supports both OFF=0 and non-zero LOW pedestal)
    private var globalOff = 0.02f
    private var globalOn = 0f
    private var hasGlobalOff = false
    private var hasGlobalCalibration = false

    // Per-slot LOW-phase perpendicular background ceiling so glowing diffuser halos / wall wash
    // during HIGH frames cannot raise perpBg and self-cancel optical contrast.
    private var slotLowPerpBg = FloatArray(RoiKernelSampler.DEFAULT_SLOT_COUNT)
    private var slotLowPerpBgR = FloatArray(RoiKernelSampler.DEFAULT_SLOT_COUNT)
    private var slotLowPerpBgG = FloatArray(RoiKernelSampler.DEFAULT_SLOT_COUNT)
    private var slotLowPerpBgB = FloatArray(RoiKernelSampler.DEFAULT_SLOT_COUNT)
    private var slotHasLowPerpBg = BooleanArray(RoiKernelSampler.DEFAULT_SLOT_COUNT)

    private var lastThresholds = FloatArray(RoiKernelSampler.DEFAULT_SLOT_COUNT) { DEFAULT_ADAPTIVE_MIDPOINT }

    fun ensureSlotCount(count: Int) {
        val target = count.coerceAtLeast(1)
        if (slotCount == target) return
        slotCount = target
        slotOff = FloatArray(target) { 0.02f }
        slotOn = FloatArray(target) { 0f }
        slotHasOn = BooleanArray(target)
        slotHasOff = BooleanArray(target)
        slotLowPerpBg = FloatArray(target)
        slotLowPerpBgR = FloatArray(target)
        slotLowPerpBgG = FloatArray(target)
        slotLowPerpBgB = FloatArray(target)
        slotHasLowPerpBg = BooleanArray(target)
        lastThresholds = FloatArray(target) { DEFAULT_ADAPTIVE_MIDPOINT }
    }

    fun reset() {
        slotOff.fill(0.02f)
        slotOn.fill(0f)
        slotHasOn.fill(false)
        slotHasOff.fill(false)
        slotLowPerpBg.fill(0f)
        slotLowPerpBgR.fill(0f)
        slotLowPerpBgG.fill(0f)
        slotLowPerpBgB.fill(0f)
        slotHasLowPerpBg.fill(false)
        globalOff = 0.02f
        globalOn = 0f
        hasGlobalOff = false
        hasGlobalCalibration = false
        lastThresholds.fill(DEFAULT_ADAPTIVE_MIDPOINT)
    }

    fun clampPerpBg(slotIdx: Int, rawPerpBg: Float): Float =
        if (slotHasLowPerpBg[slotIdx]) min(rawPerpBg, slotLowPerpBg[slotIdx]) else rawPerpBg

    fun clampPerpBgR(slotIdx: Int, rawPerpBgR: Float): Float =
        if (slotHasLowPerpBg[slotIdx]) min(rawPerpBgR, slotLowPerpBgR[slotIdx]) else rawPerpBgR

    fun clampPerpBgG(slotIdx: Int, rawPerpBgG: Float): Float =
        if (slotHasLowPerpBg[slotIdx]) min(rawPerpBgG, slotLowPerpBgG[slotIdx]) else rawPerpBgG

    fun clampPerpBgB(slotIdx: Int, rawPerpBgB: Float): Float =
        if (slotHasLowPerpBg[slotIdx]) min(rawPerpBgB, slotLowPerpBgB[slotIdx]) else rawPerpBgB

    fun recordThreshold(slotIdx: Int, midpoint: Float) {
        lastThresholds[slotIdx] = midpoint
    }

    fun updateContinuousEnvelopes(count: Int, netSignals: FloatArray) {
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

    fun computeAdaptiveThresholds(slotIdx: Int): Pair<Float, Float> {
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

    fun calibrateFromDiscovery(
        isAllOn: Boolean,
        snapshot: FrameBlobSnapshot,
        kernelSampler: RoiKernelSampler,
    ) {
        val count = snapshot.channels.size
        if (count == 0) return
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
                val bg = max(kernelSampler.rawPerpBgs[i], snapshot.channels[i].backgroundLuminance)
                if (slotHasLowPerpBg[i]) {
                    slotLowPerpBg[i] = slotLowPerpBg[i] * 0.45f + bg * 0.55f
                    slotLowPerpBgR[i] = slotLowPerpBgR[i] * 0.45f + kernelSampler.rawPerpBgR[i] * 0.55f
                    slotLowPerpBgG[i] = slotLowPerpBgG[i] * 0.45f + kernelSampler.rawPerpBgG[i] * 0.55f
                    slotLowPerpBgB[i] = slotLowPerpBgB[i] * 0.45f + kernelSampler.rawPerpBgB[i] * 0.55f
                } else {
                    slotLowPerpBg[i] = bg
                    slotLowPerpBgR[i] = kernelSampler.rawPerpBgR[i]
                    slotLowPerpBgG[i] = kernelSampler.rawPerpBgG[i]
                    slotLowPerpBgB[i] = kernelSampler.rawPerpBgB[i]
                }
                slotHasLowPerpBg[i] = true
            }
        }
    }

    fun adaptiveTelemetry(autoAdaptive: Boolean): AdaptiveBrightnessTelemetry = AdaptiveBrightnessTelemetry(
        enabled = autoAdaptive,
        calibrated = hasGlobalCalibration && (globalOn - globalOff) >= MIN_VALID_CONTRAST,
        globalOff = globalOff,
        globalOn = globalOn,
        effectiveThreshold = median(lastThresholds),
        perSlotThresholds = lastThresholds.toList(),
    )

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
        private const val MIN_VALID_CONTRAST = 0.08f
        private const val MIN_NOISE_FLOOR = 0.07f
        private const val DEFAULT_ADAPTIVE_MIDPOINT = 0.16f
    }
}
