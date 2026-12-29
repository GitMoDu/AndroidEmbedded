package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

import kotlin.math.abs
import kotlin.math.max

internal data class CellSampleDecision(
    val bit: Boolean,
    val cellBrightness: Float,
    val mid: Float,
    val missedCenter: Boolean,
    val pendingPllNudgeNs: Long,
)

internal enum class CellStepError {
    NONE,
    CONTRAST_LOST,
    TIMING_OVERRUN,
}

internal sealed interface CellStepResult {
    data object Pending : CellStepResult

    data class Completed(
        val decision: CellSampleDecision,
        val error: CellStepError = CellStepError.NONE,
    ) : CellStepResult
}

/**
 * Direct-NRZ cell timing, soft edge-locked PLL, interior sample accumulator, and adaptive
 * high/low level tracker used during locked discovery and monochrome payload decoding.
 */
internal class NrzCellClock(
    private val cellPeriodNs: Long,
    private val minContrast: Float,
) {
    var lowLevel: Float = 0f
        private set
    var highLevel: Float = 0f
        private set

    var cellStartNs: Long = 0L
        private set
    var lastTransitionNs: Long = 0L
        private set

    private var pllLevelHigh = false
    private var pllInitialized = false
    private var awaitingRecalibratedHigh = false

    private var interiorSum = 0f
    private var interiorCount = 0
    private var closestDistToCenter = Long.MAX_VALUE
    private var closestSampleVal = 0f
    private var cellHasSample = false

    fun lockFromTraining(
        cellStartNs: Long,
        lastTransitionNs: Long,
        lowLevel: Float,
        highLevel: Float,
        timestampNs: Long,
        brightness: Float,
    ) {
        this.cellStartNs = cellStartNs
        this.lastTransitionNs = lastTransitionNs
        this.lowLevel = lowLevel
        this.highLevel = highLevel
        this.pllLevelHigh = true
        this.pllInitialized = true
        this.awaitingRecalibratedHigh = false
        resetCellAccumulator()
        recordSampleForCurrentCell(timestampNs, brightness)
    }

    fun startMonochromePayload(
        payloadStartNs: Long,
        timestampNs: Long,
        brightness: Float,
        prevTs: Long,
        prevVal: Float,
    ) {
        cellStartNs = payloadStartNs
        pllLevelHigh = false
        pllInitialized = true
        lastTransitionNs = payloadStartNs
        resetCellAccumulator()

        detectPllTransition(timestampNs, brightness, prevTs, prevVal)?.let { edgeTs ->
            lastTransitionNs = max(payloadStartNs, edgeTs)
        }
        recordSampleForCurrentCell(timestampNs, brightness)
    }

    fun recalibrateLevels(
        newLow: Float,
        newHigh: Float,
        currentBrightness: Float,
        timestampNs: Long,
        resetCurrentCell: Boolean,
    ) {
        val lo = newLow.coerceIn(0f, 1f)
        val hi = max(lo + minContrast, newHigh.coerceIn(0f, 1f)).coerceAtMost(1f)
        lowLevel = lo
        highLevel = hi
        awaitingRecalibratedHigh = true
        val mid = (lo + hi) * 0.5f
        pllLevelHigh = currentBrightness >= mid
        if (resetCurrentCell) {
            resetCellAccumulator()
            recordSampleForCurrentCell(timestampNs, currentBrightness)
        }
    }

    fun stepFrame(
        timestampNs: Long,
        brightness: Float,
        prevTs: Long,
        prevVal: Float,
        isDiscovery: Boolean,
    ): CellStepResult {
        val edgeTs = detectPllTransition(timestampNs, brightness, prevTs, prevVal)
        var pendingPllNudgeNs = 0L
        if (edgeTs != null) {
            lastTransitionNs = edgeTs
            pendingPllNudgeNs = computePllNudgeNs(edgeTs, prevTs, timestampNs, isDiscovery)
        }

        val cellEndNs = cellStartNs + cellPeriodNs
        if (timestampNs < cellEndNs) {
            recordSampleForCurrentCell(timestampNs, brightness)
            if (pendingPllNudgeNs != 0L && cellHasSample) {
                val nudged = cellStartNs + pendingPllNudgeNs
                if (nudged < timestampNs && timestampNs < nudged + cellPeriodNs) {
                    cellStartNs = nudged
                }
            }
            return CellStepResult.Pending
        }

        if (!cellHasSample) {
            val prevDist = abs(prevTs - (cellStartNs + cellPeriodNs / 2L))
            val curDist = abs(timestampNs - (cellStartNs + cellPeriodNs / 2L))
            val chosen = if (prevDist <= curDist) prevVal else brightness
            recordSampleForCurrentCell(if (prevDist <= curDist) prevTs else timestampNs, chosen)
        }

        val cellBrightness = readAccumulatedCellBrightness()
        val cellMissedCenter = closestDistToCenter > (cellPeriodNs * 35L) / 100L
        val mid = (lowLevel + highLevel) * 0.5f
        val curLevelHigh = cellBrightness >= mid
        val decision = CellSampleDecision(
            bit = curLevelHigh,
            cellBrightness = cellBrightness,
            mid = mid,
            missedCenter = cellMissedCenter,
            pendingPllNudgeNs = pendingPllNudgeNs,
        )

        val levelAlpha = if (!isDiscovery) 0.12f else 0.16f
        val contrast = (highLevel - lowLevel).coerceAtLeast(minContrast)
        if (curLevelHigh && cellBrightness > mid + contrast * 0.08f) {
            if (awaitingRecalibratedHigh && !isDiscovery) {
                highLevel = max(lowLevel + minContrast, cellBrightness)
                awaitingRecalibratedHigh = false
            } else {
                highLevel = highLevel * (1f - levelAlpha) + cellBrightness * levelAlpha
            }
        } else if (!curLevelHigh && cellBrightness < mid - contrast * 0.08f) {
            lowLevel = lowLevel * (1f - levelAlpha) + cellBrightness * levelAlpha
        }
        if (highLevel - lowLevel < minContrast) {
            return CellStepResult.Completed(decision = decision, error = CellStepError.CONTRAST_LOST)
        }

        cellStartNs += cellPeriodNs
        if (pendingPllNudgeNs != 0L) {
            val nudged = cellStartNs + pendingPllNudgeNs
            cellStartNs = if (timestampNs < cellStartNs + cellPeriodNs && timestampNs >= nudged + cellPeriodNs) {
                timestampNs - cellPeriodNs + 1L
            } else {
                nudged
            }
        }
        resetCellAccumulator()

        if (timestampNs >= cellStartNs + cellPeriodNs) {
            return CellStepResult.Completed(decision = decision, error = CellStepError.TIMING_OVERRUN)
        }

        return CellStepResult.Completed(decision = decision, error = CellStepError.NONE)
    }

    fun recordSampleForCurrentCell(timestampNs: Long, brightness: Float) {
        val offset = timestampNs - cellStartNs
        val center = cellPeriodNs / 2L
        val distToCenter = abs(offset - center)
        val shouldReplace = if (!cellHasSample) {
            true
        } else {
            val contrast = (highLevel - lowLevel).coerceAtLeast(minContrast)
            val mid = (lowLevel + highLevel) * 0.5f
            val newCertainty = abs(brightness - mid)
            val oldCertainty = abs(closestSampleVal - mid)
            val transitionZone = contrast * TRANSITION_CERTAINTY_FRAC
            val edgeTieMarginNs = (cellPeriodNs * 14L) / 100L
            when {
                oldCertainty < transitionZone && newCertainty > oldCertainty &&
                    distToCenter <= closestDistToCenter + edgeTieMarginNs -> true
                newCertainty < transitionZone && oldCertainty >= transitionZone &&
                    closestDistToCenter <= distToCenter + edgeTieMarginNs -> false
                else -> distToCenter < closestDistToCenter
            }
        }
        if (shouldReplace) {
            closestDistToCenter = distToCenter
            closestSampleVal = brightness
            cellHasSample = true
        }
        val interiorLo = (cellPeriodNs * 30L) / 100L
        val interiorHi = (cellPeriodNs * 70L) / 100L
        if (offset in interiorLo..interiorHi) {
            interiorSum += brightness
            interiorCount++
        }
    }

    fun reset() {
        lowLevel = 0f
        highLevel = 0f
        cellStartNs = 0L
        lastTransitionNs = 0L
        pllLevelHigh = false
        pllInitialized = false
        awaitingRecalibratedHigh = false
        resetCellAccumulator()
    }

    private fun resetCellAccumulator() {
        interiorSum = 0f
        interiorCount = 0
        closestDistToCenter = Long.MAX_VALUE
        closestSampleVal = 0f
        cellHasSample = false
    }

    private fun readAccumulatedCellBrightness(): Float =
        if (interiorCount > 0) interiorSum / interiorCount else closestSampleVal

    private fun detectPllTransition(
        timestampNs: Long,
        brightness: Float,
        prevTs: Long,
        prevVal: Float,
    ): Long? {
        val contrast = (highLevel - lowLevel).coerceAtLeast(minContrast)
        val mid = (lowLevel + highLevel) * 0.5f
        val hyst = contrast * PLL_HYSTERESIS_FRAC
        val hiThr = mid + hyst
        val loThr = mid - hyst

        if (!pllInitialized) {
            pllLevelHigh = brightness >= mid
            pllInitialized = true
            return null
        }

        val nextHigh = when {
            brightness >= hiThr -> true
            brightness <= loThr -> false
            else -> pllLevelHigh
        }
        if (nextHigh == pllLevelHigh) return null

        pllLevelHigh = nextHigh
        return interpolateCrossingNs(prevTs, prevVal, timestampNs, brightness, mid)
    }

    private fun computePllNudgeNs(
        edgeTs: Long,
        prevTs: Long,
        curTs: Long,
        isDiscovery: Boolean,
    ): Long {
        val frameDt = curTs - prevTs
        val phaseErr = if (frameDt > cellPeriodNs / 2L) {
            if (frameDt >= cellPeriodNs) return 0L
            val relPrev = prevTs - cellStartNs
            val modPrev = ((relPrev % cellPeriodNs) + cellPeriodNs) % cellPeriodNs
            if (modPrev == 0L) return 0L
            val nextBoundary = prevTs + (cellPeriodNs - modPrev)
            if (nextBoundary <= curTs) return 0L
            val dLo = modPrev
            val dHi = nextBoundary - curTs
            val gap = cellPeriodNs - frameDt
            val residual = if (dLo <= dHi) dLo else -dHi
            val maxResidual = (gap * 42L) / 100L
            if (abs(residual) > maxResidual) return 0L
            residual
        } else {
            val rel = edgeTs - cellStartNs
            val mod = ((rel % cellPeriodNs) + cellPeriodNs) % cellPeriodNs
            val err = if (mod <= cellPeriodNs / 2L) mod else mod - cellPeriodNs
            val maxCaptureErr = (cellPeriodNs * 36L) / 100L
            if (abs(err) > maxCaptureErr) return 0L
            err
        }
        val divisor = if (isDiscovery) 3L else 4L
        val maxStep = if (isDiscovery) (cellPeriodNs * 12L) / 100L else cellPeriodNs / 10L
        return (phaseErr / divisor).coerceIn(-maxStep, maxStep)
    }

    companion object {
        private const val PLL_HYSTERESIS_FRAC = 0.14f
        private const val TRANSITION_CERTAINTY_FRAC = 0.28f

        internal fun interpolateCrossingNs(
            prevTs: Long,
            prevVal: Float,
            curTs: Long,
            curVal: Float,
            threshold: Float,
        ): Long {
            val dv = curVal - prevVal
            val alpha = if (abs(dv) > 1e-4f) {
                ((threshold - prevVal) / dv).coerceIn(0f, 1f)
            } else {
                0.5f
            }
            return prevTs + ((curTs - prevTs) * alpha).toLong()
        }
    }
}
