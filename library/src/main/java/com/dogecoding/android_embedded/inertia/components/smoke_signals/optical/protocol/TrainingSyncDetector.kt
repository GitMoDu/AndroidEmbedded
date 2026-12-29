package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

import kotlin.math.abs
import kotlin.math.max

/**
 * Result emitted by [TrainingSyncDetector] once an alternating discovery training sequence
 * locks onto the cell phase and ends on the rising edge into the held version run.
 */
internal data class TrainingLockResult(
    val edgesMatched: Int,
    val cellStartNs: Long,
    val lastTransitionNs: Long,
    val prefixCellsElapsed: Int,
    val postRiseActive: Boolean,
)

/**
 * Sliding-window brightness range tracker and alternating-edge discovery training detector
 * used during [FourBFiveBDecoder]'s `SEEK_TRAINING` stage.
 */
internal class TrainingSyncDetector(
    private val cellPeriodNs: Long,
    private val minContrast: Float,
) {
    private val levelWindowDurationNs: Long = cellPeriodNs * 6L

    private val winTs = LongArray(LEVEL_WINDOW_CAPACITY)
    private val winVal = FloatArray(LEVEL_WINDOW_CAPACITY)
    private var winHead = 0
    private var winSize = 0

    private var seekInitialized = false
    private var seekLevelHigh = false
    private var lastTrainEdgeTs = 0L
    private var lastTrainEdgeHigh = false
    private var trainRunCount = 0
    private var trainAnchorEdgeTs = 0L
    private var trainPhaseAccumNs = 0L
    private var trainRisingErrSum = 0L
    private var trainRisingCount = 0
    private var trainFallingErrSum = 0L
    private var trainFallingCount = 0
    private var activeBurstPostRiseTs = 0L
    private var activeBurstRisePeak = 0f

    var lowLevel: Float = 0f
        private set
    var highLevel: Float = 0f
        private set

    val hasActiveTrainingRun: Boolean
        get() = trainRunCount > 0

    fun setLevels(low: Float, high: Float) {
        lowLevel = low
        highLevel = high
    }

    fun pushLevelWindow(timestampNs: Long, brightness: Float) {
        val insertIdx = (winHead + winSize) % LEVEL_WINDOW_CAPACITY
        winTs[insertIdx] = timestampNs
        winVal[insertIdx] = brightness
        if (winSize < LEVEL_WINDOW_CAPACITY) {
            winSize++
        } else {
            winHead = (winHead + 1) % LEVEL_WINDOW_CAPACITY
        }
        val cutoff = timestampNs - levelWindowDurationNs
        while (winSize > 1 && winTs[winHead] < cutoff) {
            winHead = (winHead + 1) % LEVEL_WINDOW_CAPACITY
            winSize--
        }
    }

    fun processFrame(
        timestampNs: Long,
        brightness: Float,
        prevTs: Long,
        prevVal: Float,
    ): TrainingLockResult? {
        pushLevelWindow(timestampNs, brightness)
        val (fullMin, fullMax) = computeWindowMinMax(timestampNs)
        val fullContrast = fullMax - fullMin
        if (fullContrast < minContrast) {
            lowLevel = fullMin
            highLevel = fullMax
            seekInitialized = false
            trainRunCount = 0
            activeBurstPostRiseTs = 0L
            activeBurstRisePeak = 0f
            return null
        }

        if (seekInitialized && seekLevelHigh && activeBurstPostRiseTs > 0L && trainRunCount <= 1 &&
            brightness > activeBurstRisePeak
        ) {
            activeBurstRisePeak = brightness
            activeBurstPostRiseTs = timestampNs
        }

        var wMin = fullMin
        var wMax = fullMax
        if (seekInitialized && activeBurstPostRiseTs > 0L) {
            val (postMin, postMax) = computeWindowMinMax(timestampNs, minTsNs = activeBurstPostRiseTs)
            if ((postMax - postMin) >= max(minContrast, fullContrast * POST_RISE_MIN_CONTRAST_FRAC)) {
                wMin = postMin
                wMax = postMax
            }
        }

        lowLevel = wMin
        highLevel = wMax
        val contrast = wMax - wMin
        if (contrast < minContrast) {
            seekInitialized = false
            trainRunCount = 0
            activeBurstPostRiseTs = 0L
            activeBurstRisePeak = 0f
            return null
        }

        val mid = (wMin + wMax) * 0.5f
        val hyst = contrast * SEEK_HYSTERESIS_FRAC
        val hiThr = mid + hyst
        val loThr = mid - hyst

        if (!seekInitialized) {
            seekInitialized = true
            if (prevVal <= loThr && brightness >= hiThr) {
                seekLevelHigh = true
                val edgeTs = NrzCellClock.interpolateCrossingNs(prevTs, prevVal, timestampNs, brightness, mid)
                startTrainingRun(edgeTs, isHigh = true)
                activeBurstPostRiseTs = timestampNs
                activeBurstRisePeak = brightness
                return null
            } else if (prevVal >= hiThr && brightness <= loThr) {
                seekLevelHigh = false
                val edgeTs = NrzCellClock.interpolateCrossingNs(prevTs, prevVal, timestampNs, brightness, mid)
                startTrainingRun(edgeTs, isHigh = false)
                activeBurstPostRiseTs = 0L
                activeBurstRisePeak = 0f
                return null
            }
            seekLevelHigh = brightness >= mid
            if (seekLevelHigh) {
                activeBurstPostRiseTs = timestampNs
                activeBurstRisePeak = brightness
            }
            return null
        }

        val nextHigh = when {
            brightness >= hiThr -> true
            brightness <= loThr -> false
            else -> seekLevelHigh
        }

        if (nextHigh == seekLevelHigh) {
            if (trainRunCount > 0 && ((timestampNs - lastTrainEdgeTs) > (cellPeriodNs * 16L) / 10L)) {
                trainRunCount = 0
                if (brightness <= fullMin + fullContrast * 0.25f ||
                    (activeBurstPostRiseTs > 0L && (timestampNs - activeBurstPostRiseTs) > levelWindowDurationNs)
                ) {
                    activeBurstPostRiseTs = 0L
                    activeBurstRisePeak = 0f
                }
            }
            return null
        }

        seekLevelHigh = nextHigh
        val edgeTs = NrzCellClock.interpolateCrossingNs(prevTs, prevVal, timestampNs, brightness, mid)
        val returnedToPreBurstDark = brightness <= fullMin + fullContrast * 0.25f

        if (trainRunCount == 0) {
            restartTrainingRun(
                edgeTs = edgeTs,
                isHigh = nextHigh,
                timestampNs = timestampNs,
                brightness = brightness,
                returnedToPreBurstDark = returnedToPreBurstDark,
                clearExpiredOnFall = true,
            )
            return null
        }

        val dt = edgeTs - lastTrainEdgeTs
        val minTrainDt = (cellPeriodNs * 55L) / 100L
        val maxTrainDt = (cellPeriodNs * 145L) / 100L

        if (nextHigh != lastTrainEdgeHigh && dt in minTrainDt..maxTrainDt) {
            val expectedEdgeTs = trainAnchorEdgeTs + trainRunCount.toLong() * cellPeriodNs
            val errNs = edgeTs - expectedEdgeTs
            val runningMeanOffsetNs = trainPhaseAccumNs / trainRunCount.toLong()
            val errFromRunningMeanNs = errNs - runningMeanOffsetNs
            if (abs(errFromRunningMeanNs) <= (cellPeriodNs * 65L) / 100L) {
                trainPhaseAccumNs += errNs
                if (nextHigh) {
                    trainRisingErrSum += errNs
                    trainRisingCount++
                } else {
                    trainFallingErrSum += errNs
                    trainFallingCount++
                }
                trainRunCount++
                lastTrainEdgeTs = edgeTs
                lastTrainEdgeHigh = nextHigh
            } else {
                restartTrainingRun(
                    edgeTs = edgeTs,
                    isHigh = nextHigh,
                    timestampNs = timestampNs,
                    brightness = brightness,
                    returnedToPreBurstDark = returnedToPreBurstDark,
                    clearExpiredOnFall = false,
                )
                return null
            }
        } else {
            restartTrainingRun(
                edgeTs = edgeTs,
                isHigh = nextHigh,
                timestampNs = timestampNs,
                brightness = brightness,
                returnedToPreBurstDark = returnedToPreBurstDark,
                clearExpiredOnFall = false,
            )
            return null
        }

        // Lock on >= 4 alternating edges ending on a rising edge (into the held `1` run of `1 0 1 0 1 1 0`).
        // Starting from dark, edges are R-F-R-F-R (5 edges); joining mid-Cell-0 gives F-R-F-R (4 edges).
        // Weight rising and falling edge phases equally so pulse-width asymmetry (e.g., top-K
        // rolling-shutter bias or LED bloom) cancels cleanly even on an odd (5-edge) training run.
        if (trainRunCount >= MIN_TRAINING_EDGES_TO_LOCK && nextHigh) {
            val avgPhaseOffset = if (trainRisingCount > 0 && trainFallingCount > 0) {
                ((trainRisingErrSum / trainRisingCount.toLong()) + (trainFallingErrSum / trainFallingCount.toLong())) / 2L
            } else {
                trainPhaseAccumNs / trainRunCount.toLong()
            }
            var lockedCellStartNs = trainAnchorEdgeTs + (trainRunCount - 1).toLong() * cellPeriodNs + avgPhaseOffset
            if (lockedCellStartNs > timestampNs) {
                lockedCellStartNs = timestampNs
            }
            // For standard `1 0 1 0 1 1 0`:
            // - 5 edges (R-F-R-F-R): edge 5 is cell 4 start -> 4 cells (`1,0,1,0`) elapsed.
            // - 4 edges (F-R-F-R, joined mid-Cell-0): edge 1 was cell 0->1 -> 4 cells (`1,0,1,0`) elapsed.
            val prefixCellsElapsed = if (trainRunCount % 2 == 0) trainRunCount else trainRunCount - 1
            return TrainingLockResult(
                edgesMatched = trainRunCount,
                cellStartNs = lockedCellStartNs,
                lastTransitionNs = edgeTs,
                prefixCellsElapsed = prefixCellsElapsed,
                postRiseActive = activeBurstPostRiseTs > 0L,
            )
        }

        return null
    }

    fun reset() {
        winHead = 0
        winSize = 0
        seekInitialized = false
        seekLevelHigh = false
        lastTrainEdgeTs = 0L
        lastTrainEdgeHigh = false
        trainRunCount = 0
        trainAnchorEdgeTs = 0L
        trainPhaseAccumNs = 0L
        trainRisingErrSum = 0L
        trainRisingCount = 0
        trainFallingErrSum = 0L
        trainFallingCount = 0
        activeBurstPostRiseTs = 0L
        activeBurstRisePeak = 0f
        lowLevel = 0f
        highLevel = 0f
    }

    private fun restartTrainingRun(
        edgeTs: Long,
        isHigh: Boolean,
        timestampNs: Long,
        brightness: Float,
        returnedToPreBurstDark: Boolean,
        clearExpiredOnFall: Boolean,
    ) {
        startTrainingRun(edgeTs, isHigh = isHigh)
        if (isHigh) {
            if (activeBurstPostRiseTs <= 0L || (timestampNs - activeBurstPostRiseTs) > levelWindowDurationNs) {
                activeBurstPostRiseTs = timestampNs
                activeBurstRisePeak = brightness
            }
        } else if (returnedToPreBurstDark ||
            (clearExpiredOnFall && activeBurstPostRiseTs > 0L && (timestampNs - activeBurstPostRiseTs) > levelWindowDurationNs)
        ) {
            activeBurstPostRiseTs = 0L
            activeBurstRisePeak = 0f
        }
    }

    private fun startTrainingRun(edgeTs: Long, isHigh: Boolean) {
        trainRunCount = 1
        trainAnchorEdgeTs = edgeTs
        trainPhaseAccumNs = 0L
        trainRisingErrSum = 0L
        trainRisingCount = if (isHigh) 1 else 0
        trainFallingErrSum = 0L
        trainFallingCount = if (isHigh) 0 else 1
        lastTrainEdgeTs = edgeTs
        lastTrainEdgeHigh = isHigh
    }

    private fun computeWindowMinMax(nowNs: Long, minTsNs: Long = 0L): Pair<Float, Float> {
        val cutoff = max(nowNs - levelWindowDurationNs, minTsNs)
        var lo = 1f
        var hi = 0f
        var count = 0
        for (i in 0 until winSize) {
            val idx = (winHead + i) % LEVEL_WINDOW_CAPACITY
            if (winTs[idx] < cutoff) continue
            val v = winVal[idx]
            if (v < lo) lo = v
            if (v > hi) hi = v
            count++
        }
        return if (count > 0) lo to hi else 0f to 0f
    }

    companion object {
        private const val POST_RISE_MIN_CONTRAST_FRAC = 0.15f
        private const val SEEK_HYSTERESIS_FRAC = 0.14f
        private const val LEVEL_WINDOW_CAPACITY = 128
        private const val MIN_TRAINING_EDGES_TO_LOCK = 4
    }
}
