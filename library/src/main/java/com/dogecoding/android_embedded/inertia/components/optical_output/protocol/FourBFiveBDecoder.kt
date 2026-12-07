package com.dogecoding.android_embedded.inertia.components.optical_output.protocol

import kotlin.math.abs
import kotlin.math.max

/**
 * High-level discovery / physical-layer stage reported by [FourBFiveBDecoder] and the pipeline.
 */
enum class DiscoveryStage(val label: String) {
    SEEK_DISCOVERY("SEEK"),
    TRAINING("TRAIN"),
    READING_DESCRIPTOR("DESC"),
    PAYLOAD_GUARD("HANDOVER"),
    PAYLOAD_MONOCHROME("1-LANE"),
    PAYLOAD_PARALLEL("N-LANE"),
}

/**
 * Events emitted by the shared Direct-NRZ 4B/5B decoder as it progresses through Discovery v1
 * (`1 0 1 0 1 1 0` + 5-cell Profile + 100 ms handover) and (for 1-lane `0x00`) monochrome payload symbols.
 */
sealed interface FourBFiveBDecodeEvent {
    data object None : FourBFiveBDecodeEvent

    data class TrainingLocked(val edgesMatched: Int) : FourBFiveBDecodeEvent

    data class DelimiterLocked(val version: Int = DiscoveryProtocol.VERSION) : FourBFiveBDecodeEvent

    data class DescriptorValidated(
        val descriptor: DiscoveryDescriptor,
        val discoveryStartNs: Long,
        val descriptorEndNs: Long,
        val payloadStartNs: Long,
        val prefixCells: Int = DiscoveryProtocol.PREFIX_CELLS,
    ) : FourBFiveBDecodeEvent

    data class PayloadStarted(
        val descriptor: DiscoveryDescriptor,
        val payloadStartNs: Long,
    ) : FourBFiveBDecodeEvent

    data class PayloadSymbol(
        /** Decoded 4B/5B symbol: `0..15` data nibble or [FourBFiveB.TERMINATE_SYMBOL] (`16`). */
        val symbol: Int,
        val timestampNs: Long,
    ) : FourBFiveBDecodeEvent

    data class Failed(
        val reason: String,
        val isCrcError: Boolean = false,
        val notifyUser: Boolean = true,
    ) : FourBFiveBDecodeEvent
}

class FourBFiveBDecoder(
    private val cellPeriodNs: Long = DiscoveryProtocol.CELL_PERIOD_NS,
    private val handoverPeriodNs: Long = DiscoveryProtocol.PAYLOAD_HANDOVER_NS,
    private val dataIdleTimeoutNs: Long = DiscoveryProtocol.DATA_IDLE_TIMEOUT_NS,
    private val minContrast: Float = DEFAULT_MIN_CONTRAST,
) {
    private val levelWindowDurationNs: Long = cellPeriodNs * 6L

    private enum class State {
        SEEK_TRAINING,
        READ_VERSION,
        READ_PROFILE,
        PAYLOAD_HANDOVER,
        PAYLOAD_MONOCHROME,
        PAYLOAD_DELEGATED_PARALLEL,
    }

    private var state = State.SEEK_TRAINING

    private val winTs = LongArray(LEVEL_WINDOW_CAPACITY)
    private val winVal = FloatArray(LEVEL_WINDOW_CAPACITY)
    private var winHead = 0
    private var winSize = 0

    private var hasLastFrame = false
    private var lastFrameTs = 0L
    private var lastFrameVal = 0f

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
    var lastAggregateBrightness: Float = 0f
        private set
    var lastDiagTrace: String = ""
        private set

    private val diagBuf = StringBuilder(256)
    private var diagCellCount = 0
    private val payDiagBit = BooleanArray(PAYLOAD_DIAG_RING_SIZE)
    private val payDiagVal = IntArray(PAYLOAD_DIAG_RING_SIZE)
    private val payDiagMid = IntArray(PAYLOAD_DIAG_RING_SIZE)
    private val payDiagMiss = BooleanArray(PAYLOAD_DIAG_RING_SIZE)
    private val payDiagNudge = IntArray(PAYLOAD_DIAG_RING_SIZE)
    private var payDiagHead = 0
    private var payDiagCount = 0

    private var cellStartNs = 0L
    private var lastTransitionNs = 0L
    private var pllLevelHigh = false
    private var pllInitialized = false

    private var interiorSum = 0f
    private var interiorCount = 0
    private var closestDistToCenter = Long.MAX_VALUE
    private var closestSampleVal = 0f
    private var cellHasSample = false

    private var prefixCellsElapsed = 0
    private var inHighRun = false
    private var versionHoldCount = 0
    private var syncAlternationCount = 0
    private var decodedVersion = 0

    private var groupBits = 0
    private var groupBitCount = 0

    var activeDescriptor: DiscoveryDescriptor? = null
        private set
    var discoveryStartNs: Long = 0L
        private set
    var discoveryPrefixCells: Int = DiscoveryProtocol.PREFIX_CELLS
        private set
    private var handoverStartNs = 0L
    private var payloadStartNs = 0L
    private var handoverHighStartNs = -1L
    private var handoverBrightnessScaleChanged = false
    private var awaitingRecalibratedHigh = false

    val hasActiveTrainingRun: Boolean
        get() = state == State.SEEK_TRAINING && trainRunCount > 0

    fun isInHandoverInterior(timestampNs: Long): Boolean =
        state == State.PAYLOAD_HANDOVER &&
            timestampNs >= handoverStartNs + HANDOVER_EDGE_MARGIN_NS &&
            timestampNs <= payloadStartNs - HANDOVER_END_MARGIN_NS

    fun notifyHandoverBrightnessScaleChanged() {
        if (state == State.PAYLOAD_HANDOVER) {
            handoverBrightnessScaleChanged = true
            handoverHighStartNs = -1L
        }
    }

    val stage: DiscoveryStage
        get() = when (state) {
            State.SEEK_TRAINING -> DiscoveryStage.SEEK_DISCOVERY
            State.READ_VERSION -> DiscoveryStage.TRAINING
            State.READ_PROFILE -> DiscoveryStage.READING_DESCRIPTOR
            State.PAYLOAD_HANDOVER -> DiscoveryStage.PAYLOAD_GUARD
            State.PAYLOAD_MONOCHROME -> DiscoveryStage.PAYLOAD_MONOCHROME
            State.PAYLOAD_DELEGATED_PARALLEL -> DiscoveryStage.PAYLOAD_PARALLEL
        }

    fun process(timestampNs: Long, brightness: Float): FourBFiveBDecodeEvent {
        val clampedB = brightness.coerceIn(0f, 1f)
        lastAggregateBrightness = clampedB

        if (!hasLastFrame) {
            hasLastFrame = true
            lastFrameTs = timestampNs
            lastFrameVal = clampedB
            pushLevelWindow(timestampNs, clampedB)
            return FourBFiveBDecodeEvent.None
        }

        if (timestampNs <= lastFrameTs) {
            return FourBFiveBDecodeEvent.None
        }

        val frameDt = timestampNs - lastFrameTs
        val prevTs = lastFrameTs
        val prevVal = lastFrameVal

        val event: FourBFiveBDecodeEvent = when (state) {
            State.SEEK_TRAINING -> processSeekTraining(timestampNs, clampedB, prevTs, prevVal)
            State.READ_VERSION -> processEncodedCellFrame(timestampNs, clampedB, prevTs, prevVal, frameDt)
            State.READ_PROFILE -> processEncodedCellFrame(timestampNs, clampedB, prevTs, prevVal, frameDt)
            State.PAYLOAD_HANDOVER -> processPayloadHandover(timestampNs, clampedB, prevTs, prevVal, frameDt)
            State.PAYLOAD_MONOCHROME -> processEncodedCellFrame(timestampNs, clampedB, prevTs, prevVal, frameDt)
            State.PAYLOAD_DELEGATED_PARALLEL -> FourBFiveBDecodeEvent.None
        }

        if (event is FourBFiveBDecodeEvent.Failed && state == State.SEEK_TRAINING) {
            processSeekTraining(timestampNs, clampedB, prevTs, prevVal)
        }

        lastFrameTs = timestampNs
        lastFrameVal = clampedB
        return event
    }

    fun recalibrateLevels(
        newLow: Float,
        newHigh: Float,
        currentBrightness: Float,
        timestampNs: Long,
    ) {
        val lo = newLow.coerceIn(0f, 1f)
        val hi = max(lo + minContrast, newHigh.coerceIn(0f, 1f)).coerceAtMost(1f)
        val cur = currentBrightness.coerceIn(0f, 1f)
        lowLevel = lo
        highLevel = hi
        awaitingRecalibratedHigh = true
        lastAggregateBrightness = cur
        lastFrameVal = cur
        val mid = (lo + hi) * 0.5f
        pllLevelHigh = cur >= mid
        if (state == State.PAYLOAD_MONOCHROME) {
            resetCellAccumulator()
            recordSampleForCurrentCell(timestampNs, cur)
        }
    }

    fun reset() {
        state = State.SEEK_TRAINING
        winHead = 0
        winSize = 0
        hasLastFrame = false
        lastFrameTs = 0L
        lastFrameVal = 0f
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
        cellStartNs = 0L
        lastTransitionNs = 0L
        pllLevelHigh = false
        pllInitialized = false
        resetCellAccumulator()
        prefixCellsElapsed = 0
        inHighRun = false
        versionHoldCount = 0
        syncAlternationCount = 0
        decodedVersion = 0
        groupBits = 0
        groupBitCount = 0
        activeDescriptor = null
        discoveryStartNs = 0L
        discoveryPrefixCells = DiscoveryProtocol.PREFIX_CELLS
        handoverStartNs = 0L
        payloadStartNs = 0L
        handoverHighStartNs = -1L
        handoverBrightnessScaleChanged = false
        awaitingRecalibratedHigh = false
        diagBuf.setLength(0)
        diagCellCount = 0
        payDiagHead = 0
        payDiagCount = 0
    }

    private fun failAndResetToSeek(
        reason: String,
        isCrcError: Boolean = false,
        notifyUser: Boolean = true,
    ): FourBFiveBDecodeEvent.Failed {
        val payTail = if (state == State.PAYLOAD_MONOCHROME && payDiagCount > 0) {
            buildString {
                append(" |P ")
                val start = (payDiagHead - payDiagCount + PAYLOAD_DIAG_RING_SIZE) % PAYLOAD_DIAG_RING_SIZE
                for (i in 0 until payDiagCount) {
                    val idx = (start + i) % PAYLOAD_DIAG_RING_SIZE
                    append(if (payDiagBit[idx]) '1' else '0')
                        .append(':')
                        .append(payDiagVal[idx])
                        .append('/')
                        .append(payDiagMid[idx])
                    if (payDiagMiss[idx]) append('!')
                    if (payDiagNudge[idx] != Int.MIN_VALUE) {
                        append('~').append(payDiagNudge[idx])
                    }
                    append(' ')
                }
            }
        } else {
            ""
        }
        lastDiagTrace = "st=$state lo=${"%.2f".format(lowLevel)} hi=${"%.2f".format(highLevel)} " +
            "v=$decodedVersion hold=$versionHoldCount grp=${groupBits.toString(2).padStart(groupBitCount, '0')}/$groupBitCount " +
            "trace=[$diagBuf$payTail]"
        val savedTs = lastFrameTs
        val savedVal = lastFrameVal
        val savedHas = hasLastFrame
        reset()
        hasLastFrame = savedHas
        lastFrameTs = savedTs
        lastFrameVal = savedVal
        if (savedHas) {
            pushLevelWindow(savedTs, savedVal)
        }
        return FourBFiveBDecodeEvent.Failed(reason = reason, isCrcError = isCrcError, notifyUser = notifyUser)
    }

    private fun processSeekTraining(
        timestampNs: Long,
        brightness: Float,
        prevTs: Long,
        prevVal: Float,
    ): FourBFiveBDecodeEvent {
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
            return FourBFiveBDecodeEvent.None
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
            return FourBFiveBDecodeEvent.None
        }

        val mid = (wMin + wMax) * 0.5f
        val hyst = contrast * SEEK_HYSTERESIS_FRAC
        val hiThr = mid + hyst
        val loThr = mid - hyst

        if (!seekInitialized) {
            seekInitialized = true
            if (prevVal <= loThr && brightness >= hiThr) {
                seekLevelHigh = true
                val edgeTs = interpolateCrossingNs(prevTs, prevVal, timestampNs, brightness, mid)
                startTrainingRun(edgeTs, isHigh = true)
                activeBurstPostRiseTs = timestampNs
                activeBurstRisePeak = brightness
                return FourBFiveBDecodeEvent.None
            } else if (prevVal >= hiThr && brightness <= loThr) {
                seekLevelHigh = false
                val edgeTs = interpolateCrossingNs(prevTs, prevVal, timestampNs, brightness, mid)
                startTrainingRun(edgeTs, isHigh = false)
                activeBurstPostRiseTs = 0L
                activeBurstRisePeak = 0f
                return FourBFiveBDecodeEvent.None
            }
            seekLevelHigh = brightness >= mid
            if (seekLevelHigh) {
                activeBurstPostRiseTs = timestampNs
                activeBurstRisePeak = brightness
            }
            return FourBFiveBDecodeEvent.None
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
            return FourBFiveBDecodeEvent.None
        }

        seekLevelHigh = nextHigh
        val edgeTs = interpolateCrossingNs(prevTs, prevVal, timestampNs, brightness, mid)
        val returnedToPreBurstDark = brightness <= fullMin + fullContrast * 0.25f

        if (trainRunCount == 0) {
            startTrainingRun(edgeTs, isHigh = nextHigh)
            if (nextHigh) {
                if (activeBurstPostRiseTs <= 0L || (timestampNs - activeBurstPostRiseTs) > levelWindowDurationNs) {
                    activeBurstPostRiseTs = timestampNs
                    activeBurstRisePeak = brightness
                }
            } else if (returnedToPreBurstDark ||
                (activeBurstPostRiseTs > 0L && (timestampNs - activeBurstPostRiseTs) > levelWindowDurationNs)
            ) {
                activeBurstPostRiseTs = 0L
                activeBurstRisePeak = 0f
            }
            return FourBFiveBDecodeEvent.None
        }

        val dt = edgeTs - lastTrainEdgeTs
        val minTrainDt = (cellPeriodNs * 55L) / 100L
        val maxTrainDt = (cellPeriodNs * 145L) / 100L

        if (nextHigh != lastTrainEdgeHigh && dt in minTrainDt..maxTrainDt) {
            val expectedEdgeTs = trainAnchorEdgeTs + trainRunCount.toLong() * cellPeriodNs
            val errNs = edgeTs - expectedEdgeTs
            if (abs(errNs) <= (cellPeriodNs * 65L) / 100L) {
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
                startTrainingRun(edgeTs, isHigh = nextHigh)
                if (nextHigh) {
                    if (activeBurstPostRiseTs <= 0L || (timestampNs - activeBurstPostRiseTs) > levelWindowDurationNs) {
                        activeBurstPostRiseTs = timestampNs
                        activeBurstRisePeak = brightness
                    }
                } else if (returnedToPreBurstDark) {
                    activeBurstPostRiseTs = 0L
                    activeBurstRisePeak = 0f
                }
                return FourBFiveBDecodeEvent.None
            }
        } else {
            startTrainingRun(edgeTs, isHigh = nextHigh)
            if (nextHigh) {
                if (activeBurstPostRiseTs <= 0L || (timestampNs - activeBurstPostRiseTs) > levelWindowDurationNs) {
                    activeBurstPostRiseTs = timestampNs
                    activeBurstRisePeak = brightness
                }
            } else if (returnedToPreBurstDark) {
                activeBurstPostRiseTs = 0L
                activeBurstRisePeak = 0f
            }
            return FourBFiveBDecodeEvent.None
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
            cellStartNs = trainAnchorEdgeTs + (trainRunCount - 1).toLong() * cellPeriodNs + avgPhaseOffset
            if (cellStartNs > timestampNs) {
                cellStartNs = timestampNs
            }
            pllLevelHigh = true
            pllInitialized = true
            lastTransitionNs = edgeTs
            // For standard `1 0 1 0 1 1 0`:
            // - 5 edges (R-F-R-F-R): edge 5 is cell 4 start -> 4 cells (`1,0,1,0`) elapsed.
            // - 4 edges (F-R-F-R, joined mid-Cell-0): edge 1 was cell 0->1 -> 4 cells (`1,0,1,0`) elapsed.
            prefixCellsElapsed = if (trainRunCount % 2 == 0) trainRunCount else trainRunCount - 1
            inHighRun = false
            versionHoldCount = 0
            syncAlternationCount = 0
            decodedVersion = 0
            groupBits = 0
            groupBitCount = 0
            resetCellAccumulator()
            recordSampleForCurrentCell(timestampNs, brightness)
            diagBuf.setLength(0)
            diagCellCount = 0
            diagBuf.append("T(e=").append(trainRunCount)
                .append(",off=").append((timestampNs - cellStartNs) / 1_000_000L)
                .append("ms,pr=").append(if (activeBurstPostRiseTs > 0L) 1 else 0)
                .append(") ")
            state = State.READ_VERSION
            return FourBFiveBDecodeEvent.TrainingLocked(edgesMatched = trainRunCount)
        }

        return FourBFiveBDecodeEvent.None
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

    private fun processEncodedCellFrame(
        timestampNs: Long,
        brightness: Float,
        prevTs: Long,
        prevVal: Float,
        frameDt: Long,
    ): FourBFiveBDecodeEvent {
        if (frameDt > (cellPeriodNs * 7L) / 4L) {
            return failAndResetToSeek(
                reason = "Camera frame gap (${frameDt / 1_000_000L} ms) lost cell timing",
                notifyUser = state != State.READ_VERSION,
            )
        }

        if (lastTransitionNs > 0L && (timestampNs - lastTransitionNs) >= dataIdleTimeoutNs) {
            return failAndResetToSeek(
                reason = when (state) {
                    State.PAYLOAD_MONOCHROME -> "Monochrome payload timed out (no transition for 500 ms)"
                    else -> "Discovery timed out (no transition for 500 ms)"
                },
                notifyUser = state == State.READ_PROFILE || state == State.PAYLOAD_MONOCHROME,
            )
        }

        val edgeTs = detectPllTransition(timestampNs, brightness, prevTs, prevVal)
        var pendingPllNudgeNs = 0L
        if (edgeTs != null) {
            lastTransitionNs = edgeTs
            pendingPllNudgeNs = computePllNudgeNs(edgeTs, prevTs, timestampNs)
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
            return FourBFiveBDecodeEvent.None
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

        if ((state == State.READ_VERSION || state == State.READ_PROFILE) && diagCellCount < 32) {
            diagCellCount++
            diagBuf.append(if (curLevelHigh) '1' else '0')
                .append(':')
                .append((cellBrightness * 100f).toInt())
                .append('/')
                .append((mid * 100f).toInt())
            if (cellMissedCenter) diagBuf.append('!')
            if (pendingPllNudgeNs != 0L) {
                diagBuf.append('~').append(pendingPllNudgeNs / 1_000_000L)
            }
            diagBuf.append(' ')
        } else if (state == State.PAYLOAD_MONOCHROME) {
            val idx = payDiagHead
            payDiagBit[idx] = curLevelHigh
            payDiagVal[idx] = (cellBrightness * 100f).toInt()
            payDiagMid[idx] = (mid * 100f).toInt()
            payDiagMiss[idx] = cellMissedCenter
            payDiagNudge[idx] = if (pendingPllNudgeNs != 0L) (pendingPllNudgeNs / 1_000_000L).toInt() else Int.MIN_VALUE
            payDiagHead = (idx + 1) % PAYLOAD_DIAG_RING_SIZE
            if (payDiagCount < PAYLOAD_DIAG_RING_SIZE) payDiagCount++
        }

        val levelAlpha = if (state == State.PAYLOAD_MONOCHROME) 0.12f else 0.16f
        val contrast = (highLevel - lowLevel).coerceAtLeast(minContrast)
        if (curLevelHigh && cellBrightness > mid + contrast * 0.08f) {
            if (awaitingRecalibratedHigh && state == State.PAYLOAD_MONOCHROME) {
                highLevel = max(lowLevel + minContrast, cellBrightness)
                awaitingRecalibratedHigh = false
            } else {
                highLevel = highLevel * (1f - levelAlpha) + cellBrightness * levelAlpha
            }
        } else if (!curLevelHigh && cellBrightness < mid - contrast * 0.08f) {
            lowLevel = lowLevel * (1f - levelAlpha) + cellBrightness * levelAlpha
        }
        if (highLevel - lowLevel < minContrast) {
            return failAndResetToSeek(
                reason = "Lost optical signal contrast",
                notifyUser = state != State.READ_VERSION,
            )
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
            return failAndResetToSeek(
                reason = "Direct-NRZ cell timing overrun",
                notifyUser = state != State.READ_VERSION,
            )
        }

        val event = onDecodedBit(curLevelHigh, timestampNs)
        if (state == State.READ_VERSION || state == State.READ_PROFILE || state == State.PAYLOAD_MONOCHROME) {
            recordSampleForCurrentCell(timestampNs, brightness)
        }
        return event
    }

    private fun onDecodedBit(bit: Boolean, timestampNs: Long): FourBFiveBDecodeEvent {
        return when (state) {
            State.READ_VERSION -> {
                prefixCellsElapsed++
                if (bit) {
                    if (!inHighRun) {
                        inHighRun = true
                        versionHoldCount = 0
                    } else {
                        versionHoldCount++
                        if (versionHoldCount > MAX_VERSION_HOLDS) {
                            return failAndResetToSeek(
                                reason = "Discovery version hold exceeded maximum ($MAX_VERSION_HOLDS)",
                                notifyUser = false,
                            )
                        }
                    }
                    FourBFiveBDecodeEvent.None
                } else {
                    when {
                        inHighRun && versionHoldCount >= 1 -> {
                            decodedVersion = versionHoldCount
                            if (decodedVersion != DiscoveryProtocol.VERSION) {
                                failAndResetToSeek(
                                    reason = "Unsupported discovery version $decodedVersion (expected v${DiscoveryProtocol.VERSION})",
                                    notifyUser = true,
                                )
                            } else {
                                groupBits = 0
                                groupBitCount = 0
                                diagBuf.append("|V").append(decodedVersion).append(' ')
                                state = State.READ_PROFILE
                                FourBFiveBDecodeEvent.DelimiterLocked(version = decodedVersion)
                            }
                        }
                        inHighRun && versionHoldCount == 0 -> {
                            // Extended alternating sync pair (`1 0`) before the held `1` run.
                            inHighRun = false
                            syncAlternationCount++
                            if (syncAlternationCount > MAX_SYNC_ALTERNATIONS) {
                                failAndResetToSeek(
                                    reason = "Discovery version hold not found after extended sync",
                                    notifyUser = false,
                                )
                            } else {
                                FourBFiveBDecodeEvent.None
                            }
                        }
                        else -> {
                            failAndResetToSeek(
                                reason = "Discovery sync broken by consecutive LOW cells",
                                notifyUser = false,
                            )
                        }
                    }
                }
            }

            State.READ_PROFILE -> {
                groupBits = (groupBits shl 1) or (if (bit) 1 else 0)
                groupBitCount++
                if (groupBitCount < DiscoveryProtocol.PROFILE_CELLS) {
                    return FourBFiveBDecodeEvent.None
                }

                val code5 = groupBits
                groupBits = 0
                groupBitCount = 0
                val profileId = FourBFiveB.decodeGroup(code5)
                if (profileId == FourBFiveB.INVALID_GROUP || profileId == FourBFiveB.TERMINATE_SYMBOL) {
                    return failAndResetToSeek(
                        reason = "Invalid 4B/5B profile symbol 0x${"%02X".format(code5)} in discovery",
                        notifyUser = true,
                    )
                }

                when (val valid = DiscoveryProtocol.validateProfile(decodedVersion, profileId)) {
                    is DiscoveryProtocol.ValidationResult.Invalid -> failAndResetToSeek(
                        reason = valid.reason,
                        notifyUser = true,
                    )
                    is DiscoveryProtocol.ValidationResult.Valid -> {
                        val descEndNs = cellStartNs
                        val totalDiscCells = prefixCellsElapsed + DiscoveryProtocol.PROFILE_CELLS
                        val discStartNs = descEndNs - totalDiscCells.toLong() * cellPeriodNs
                        val payStartNs = descEndNs + handoverPeriodNs
                        activeDescriptor = valid.descriptor
                        discoveryStartNs = discStartNs
                        discoveryPrefixCells = prefixCellsElapsed
                        handoverStartNs = descEndNs
                        payloadStartNs = payStartNs
                        handoverHighStartNs = -1L
                        handoverBrightnessScaleChanged = false
                        state = State.PAYLOAD_HANDOVER
                        FourBFiveBDecodeEvent.DescriptorValidated(
                            descriptor = valid.descriptor,
                            discoveryStartNs = discStartNs,
                            descriptorEndNs = descEndNs,
                            payloadStartNs = payStartNs,
                            prefixCells = prefixCellsElapsed,
                        )
                    }
                }
            }

            State.PAYLOAD_MONOCHROME -> {
                groupBits = (groupBits shl 1) or (if (bit) 1 else 0)
                groupBitCount++
                if (groupBitCount < DiscoveryProtocol.CELLS_PER_GROUP) {
                    return FourBFiveBDecodeEvent.None
                }
                val code5 = groupBits
                groupBits = 0
                groupBitCount = 0
                val symbol = FourBFiveB.decodeGroup(code5)
                if (symbol == FourBFiveB.INVALID_GROUP) {
                    failAndResetToSeek(
                        reason = "Invalid 4B/5B group 0x${"%02X".format(code5)} in monochrome payload",
                        notifyUser = true,
                    )
                } else {
                    FourBFiveBDecodeEvent.PayloadSymbol(
                        symbol = symbol,
                        timestampNs = timestampNs,
                    )
                }
            }

            else -> FourBFiveBDecodeEvent.None
        }
    }

    private fun processPayloadHandover(
        timestampNs: Long,
        brightness: Float,
        prevTs: Long,
        prevVal: Float,
        frameDt: Long,
    ): FourBFiveBDecodeEvent {
        val desc = activeDescriptor ?: return failAndResetToSeek("Missing descriptor in handover", notifyUser = false)

        val handoverMs = handoverPeriodNs / 1_000_000L
        if (frameDt > HANDOVER_MAX_FRAME_GAP_NS) {
            return failAndResetToSeek("Camera stalled during $handoverMs ms payload handover", notifyUser = true)
        }

        if (timestampNs < payloadStartNs) {
            if (!handoverBrightnessScaleChanged) {
                val mid = (lowLevel + highLevel) * 0.5f
                val contrast = (highLevel - lowLevel).coerceAtLeast(minContrast)
                val interiorStart = handoverStartNs + HANDOVER_EDGE_MARGIN_NS
                val interiorEnd = payloadStartNs - HANDOVER_END_MARGIN_NS
                if (timestampNs in interiorStart..interiorEnd) {
                    if (brightness > mid + contrast * 0.22f) {
                        if (handoverHighStartNs < 0L) {
                            handoverHighStartNs = timestampNs
                        } else if ((timestampNs - handoverHighStartNs) >= HANDOVER_MAX_HIGH_DURATION_NS) {
                            return failAndResetToSeek(
                                reason = "Signal went HIGH during $handoverMs ms payload handover",
                                notifyUser = true,
                            )
                        }
                    } else {
                        handoverHighStartNs = -1L
                    }
                }
            }
            return FourBFiveBDecodeEvent.None
        }

        if ((timestampNs - payloadStartNs) > cellPeriodNs) {
            return failAndResetToSeek("Missed payload start window after $handoverMs ms handover", notifyUser = true)
        }

        return if (desc.profile.isMonochrome) {
            state = State.PAYLOAD_MONOCHROME
            cellStartNs = payloadStartNs
            pllLevelHigh = false
            pllInitialized = true
            lastTransitionNs = payloadStartNs
            payDiagHead = 0
            payDiagCount = 0
            groupBits = 0
            groupBitCount = 0
            resetCellAccumulator()

            detectPllTransition(timestampNs, brightness, prevTs, prevVal)?.let { edgeTs ->
                lastTransitionNs = max(payloadStartNs, edgeTs)
            }
            recordSampleForCurrentCell(timestampNs, brightness)

            FourBFiveBDecodeEvent.PayloadStarted(
                descriptor = desc,
                payloadStartNs = payloadStartNs,
            )
        } else {
            state = State.PAYLOAD_DELEGATED_PARALLEL
            FourBFiveBDecodeEvent.PayloadStarted(
                descriptor = desc,
                payloadStartNs = payloadStartNs,
            )
        }
    }

    private fun resetCellAccumulator() {
        interiorSum = 0f
        interiorCount = 0
        closestDistToCenter = Long.MAX_VALUE
        closestSampleVal = 0f
        cellHasSample = false
    }

    private fun recordSampleForCurrentCell(timestampNs: Long, brightness: Float) {
        val offset = timestampNs - cellStartNs
        val center = cellPeriodNs / 2L
        val distToCenter = abs(offset - center)
        if (!cellHasSample || distToCenter < closestDistToCenter) {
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

    private fun computePllNudgeNs(edgeTs: Long, prevTs: Long, curTs: Long): Long {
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
        val isDiscovery = state == State.READ_VERSION || state == State.READ_PROFILE
        val divisor = if (isDiscovery) 3L else 4L
        val maxStep = if (isDiscovery) (cellPeriodNs * 12L) / 100L else cellPeriodNs / 10L
        return (phaseErr / divisor).coerceIn(-maxStep, maxStep)
    }

    private fun interpolateCrossingNs(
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

    private fun pushLevelWindow(timestampNs: Long, brightness: Float) {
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
        private const val DEFAULT_MIN_CONTRAST = 0.08f
        private const val POST_RISE_MIN_CONTRAST_FRAC = 0.15f
        private const val SEEK_HYSTERESIS_FRAC = 0.14f
        private const val PLL_HYSTERESIS_FRAC = 0.14f
        private const val LEVEL_WINDOW_CAPACITY = 128

        private const val MIN_TRAINING_EDGES_TO_LOCK = 4
        private const val MAX_VERSION_HOLDS = 16
        private const val MAX_SYNC_ALTERNATIONS = 12

        private const val HANDOVER_EDGE_MARGIN_NS = 8_000_000L
        private const val HANDOVER_END_MARGIN_NS = 6_000_000L
        private const val HANDOVER_MAX_HIGH_DURATION_NS = 15_000_000L
        private const val HANDOVER_MAX_FRAME_GAP_NS = 90_000_000L
        private const val PAYLOAD_DIAG_RING_SIZE = 20
    }
}
