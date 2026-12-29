package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/**
 * Events emitted by [ParallelLaneDecoder] while demodulating a SmokeSignals Optical v1 parallel
 * Direct-NRZ 4B/5B payload (mono `0x01..0x06` or RGB `0x08..0x0E`).
 */
sealed interface ParallelLaneEvent {
    data object None : ParallelLaneEvent

    data class GroupDecoded(
        /** Decoded per-stream symbols (`0..15` data nibbles or [FourBFiveB.TERMINATE_SYMBOL]). */
        val nibbles: IntArray,
        val timestampNs: Long,
        val groupIndex: Long,
    ) : ParallelLaneEvent {
        override fun equals(other: Any?): Boolean =
            this === other || (
                other is GroupDecoded &&
                    nibbles.contentEquals(other.nibbles) &&
                    timestampNs == other.timestampNs &&
                    groupIndex == other.groupIndex
                )

        override fun hashCode(): Int {
            var result = nibbles.contentHashCode()
            result = 31 * result + timestampNs.hashCode()
            result = 31 * result + groupIndex.hashCode()
            return result
        }
    }

    data class Failed(val reason: String) : ParallelLaneEvent
}

class ParallelLaneDecoder(
    private val cellPeriodNs: Long = DiscoveryProtocol.CELL_PERIOD_NS,
    private val dataIdleTimeoutNs: Long = DiscoveryProtocol.DATA_IDLE_TIMEOUT_NS,
    private val minContrast: Float = DEFAULT_MIN_CONTRAST,
) {
    private var active = false

    var laneCount: Int = 4
        private set

    private var cellStartNs = 0L
    private var lastTransitionNs = 0L

    private var lanePhaseOffsetNs = LongArray(4)

    private var hasLastFrame = false
    private var lastFrameTs = 0L
    private var lastFrameVals = FloatArray(4)

    private var laneLow = FloatArray(4)
    private var laneHigh = FloatArray(4) { 1f }
    private var laneAwaitingHigh = BooleanArray(4)

    private var prevLaneHigh = BooleanArray(4)
    private var pllLaneHigh = BooleanArray(4)
    private var pllInitialized = false

    private var interiorSum = FloatArray(4)
    private var interiorCount = IntArray(4)
    private var closestDistToCenter = LongArray(4) { Long.MAX_VALUE }
    private var closestSampleVals = FloatArray(4)
    private var cellHasSample = BooleanArray(4)

    private var laneGroupBits = IntArray(4)
    private var groupBitCount = 0

    private val diagBits = Array(DIAG_MAX_LANES) { BooleanArray(DIAG_CELL_RING_SIZE) }
    private val diagVals = Array(DIAG_MAX_LANES) { IntArray(DIAG_CELL_RING_SIZE) }
    private var diagHead = 0
    private var diagCount = 0

    private val frameDiagOffMs = IntArray(DIAG_FRAME_RING_SIZE)
    private val frameDiagL0 = IntArray(DIAG_FRAME_RING_SIZE)
    private val frameDiagL1 = IntArray(DIAG_FRAME_RING_SIZE)
    private var frameDiagHead = 0
    private var frameDiagCount = 0

    var lastDiagTrace: String = ""
        private set

    var groupsDecoded: Long = 0L
        private set

    val isActive: Boolean
        get() = active

    val currentGroupBitCount: Int
        get() = groupBitCount

    fun currentLaneLevels(): BooleanArray = prevLaneHigh.copyOf(laneCount)

    private fun allocateLaneBuffers(n: Int) {
        if (laneLow.size != n) {
            lanePhaseOffsetNs = LongArray(n)
            lastFrameVals = FloatArray(n)
            laneLow = FloatArray(n)
            laneHigh = FloatArray(n) { 1f }
            laneAwaitingHigh = BooleanArray(n)
            prevLaneHigh = BooleanArray(n)
            pllLaneHigh = BooleanArray(n)
            interiorSum = FloatArray(n)
            interiorCount = IntArray(n)
            closestDistToCenter = LongArray(n) { Long.MAX_VALUE }
            closestSampleVals = FloatArray(n)
            cellHasSample = BooleanArray(n)
            laneGroupBits = IntArray(n)
        }
    }

    fun start(
        laneCount: Int,
        payloadStartNs: Long,
        initialLaneLow: FloatArray,
        initialLaneHigh: FloatArray,
        prevFrameTimestampNs: Long = 0L,
        prevFrameValues: FloatArray? = null,
        awaitingHighCalibration: BooleanArray? = null,
    ) {
        require(DiscoveryProtocol.isSupportedStreamCount(laneCount)) {
            "Unsupported v1 stream count: $laneCount"
        }
        allocateLaneBuffers(laneCount)
        this.laneCount = laneCount
        reset()
        active = true
        cellStartNs = payloadStartNs
        lastTransitionNs = payloadStartNs
        prevLaneHigh.fill(false)
        pllLaneHigh.fill(false)
        pllInitialized = true

        for (l in 0 until laneCount) {
            val lo = initialLaneLow.getOrElse(l) { 0f }.coerceIn(0f, 1f)
            val hi = initialLaneHigh.getOrElse(l) { 1f }.coerceIn(0f, 1f)
            laneLow[l] = lo
            laneHigh[l] = max(hi, lo + minContrast)
            laneAwaitingHigh[l] = awaitingHighCalibration?.getOrElse(l) { false } ?: false
        }

        if (prevFrameTimestampNs > 0L && prevFrameValues != null && prevFrameValues.size >= laneCount) {
            hasLastFrame = true
            lastFrameTs = prevFrameTimestampNs
            for (l in 0 until laneCount) {
                lastFrameVals[l] = prevFrameValues[l].coerceIn(0f, 1f)
            }
        }
    }

    fun process(timestampNs: Long, laneValues: FloatArray): ParallelLaneEvent {
        if (!active) return ParallelLaneEvent.None
        val n = laneCount
        if (laneValues.size < n) {
            return failAndReset("Expected $n optical streams, got ${laneValues.size}")
        }

        if (hasLastFrame && timestampNs <= lastFrameTs) {
            return ParallelLaneEvent.None
        }

        val frameDt = if (hasLastFrame) timestampNs - lastFrameTs else 0L
        val prevTs = lastFrameTs

        if (hasLastFrame && frameDt > (cellPeriodNs * 7L) / 4L) {
            return failAndReset("Camera frame gap (${frameDt / 1_000_000L} ms) lost $n-stream cell timing")
        }

        if (lastTransitionNs > 0L && (timestampNs - lastTransitionNs) >= dataIdleTimeoutNs) {
            return failAndReset("$n-stream payload timed out (no transition for ${dataIdleTimeoutNs / 1_000_000L} ms)")
        }

        frameDiagOffMs[frameDiagHead] = ((timestampNs - cellStartNs) / 1_000_000L).toInt()
        frameDiagL0[frameDiagHead] = (laneValues[0].coerceIn(0f, 1f) * 100f).toInt()
        frameDiagL1[frameDiagHead] = if (n >= 2) (laneValues[1].coerceIn(0f, 1f) * 100f).toInt() else 0
        frameDiagHead = (frameDiagHead + 1) % DIAG_FRAME_RING_SIZE
        if (frameDiagCount < DIAG_FRAME_RING_SIZE) frameDiagCount++

        for (l in 0 until n) {
            if (laneAwaitingHigh[l]) {
                val curVal = laneValues[l].coerceIn(0f, 1f)
                if (curVal > laneHigh[l] && curVal >= laneLow[l] + minContrast) {
                    laneHigh[l] = curVal
                }
            }
        }

        val maxSkewNs = cellPeriodNs / 4L
        var pllErrSum = 0L
        var pllErrCount = 0
        if (hasLastFrame) {
            for (l in 0 until n) {
                val curVal = laneValues[l].coerceIn(0f, 1f)
                val edgeTs = detectLanePllTransition(l, timestampNs, curVal, prevTs, lastFrameVals[l])
                if (edgeTs != null) {
                    if (edgeTs > lastTransitionNs) {
                        lastTransitionNs = edgeTs
                    }
                    val laneRefStart = cellStartNs + lanePhaseOffsetNs[l]
                    val laneErr = computePhaseErrorNs(edgeTs, prevTs, timestampNs, laneRefStart)
                    if (laneErr != null) {
                        pllErrSum += laneErr
                        pllErrCount++
                        if (n >= 2) {
                            val step = (laneErr / 5L).coerceIn(-cellPeriodNs / 12L, cellPeriodNs / 12L)
                            lanePhaseOffsetNs[l] = (lanePhaseOffsetNs[l] + step).coerceIn(-maxSkewNs, maxSkewNs)
                        }
                    }
                }
            }
            if (n >= 2 && pllErrCount > 0) {
                var meanOffset = 0L
                for (l in 0 until n) meanOffset += lanePhaseOffsetNs[l]
                meanOffset /= n.toLong()
                if (meanOffset != 0L) {
                    for (l in 0 until n) {
                        lanePhaseOffsetNs[l] = (lanePhaseOffsetNs[l] - meanOffset).coerceIn(-maxSkewNs, maxSkewNs)
                    }
                }
            }
        } else {
            for (l in 0 until n) {
                val curVal = laneValues[l].coerceIn(0f, 1f)
                val mid = (laneLow[l] + laneHigh[l]) * 0.5f
                pllLaneHigh[l] = curVal >= mid
            }
            pllInitialized = true
        }

        val pendingPllNudgeNs = if (pllErrCount > 0) {
            val meanErr = pllErrSum / pllErrCount.toLong()
            val maxStep = cellPeriodNs / 10L
            (meanErr / 4L).coerceIn(-maxStep, maxStep)
        } else {
            0L
        }

        val cellEndNs = cellStartNs + cellPeriodNs
        if (timestampNs < cellEndNs) {
            recordSampleForCurrentCell(timestampNs, laneValues)
            if (pendingPllNudgeNs != 0L && cellHasSample[0]) {
                val nudged = cellStartNs + pendingPllNudgeNs
                if (nudged < timestampNs && timestampNs < nudged + cellPeriodNs) {
                    cellStartNs = nudged
                }
            }
            saveLastFrame(timestampNs, laneValues)
            return ParallelLaneEvent.None
        }

        for (l in 0 until n) {
            if (!cellHasSample[l]) {
                val centerNs = cellStartNs + lanePhaseOffsetNs[l] + cellPeriodNs / 2L
                val usePrev = hasLastFrame && abs(prevTs - centerNs) <= abs(timestampNs - centerNs)
                val chosenVal = if (usePrev) lastFrameVals[l] else laneValues[l].coerceIn(0f, 1f)
                recordLaneSample(l, if (usePrev) prevTs else timestampNs, chosenVal)
            }
        }

        val diagSlot = diagHead
        for (l in 0 until n) {
            val cellBrightness = readAccumulatedLaneBrightness(l)
            val mid = (laneLow[l] + laneHigh[l]) * 0.5f
            val curHigh = cellBrightness >= mid
            prevLaneHigh[l] = curHigh

            if (l < DIAG_MAX_LANES) {
                diagBits[l][diagSlot] = curHigh
                diagVals[l][diagSlot] = (cellBrightness * 100f).toInt()
            }

            val contrast = (laneHigh[l] - laneLow[l]).coerceAtLeast(minContrast)
            if (curHigh && cellBrightness > mid + contrast * 0.25f) {
                if (laneAwaitingHigh[l]) {
                    laneHigh[l] = max(laneLow[l] + minContrast, cellBrightness)
                    laneAwaitingHigh[l] = false
                } else {
                    laneHigh[l] = laneHigh[l] * (1f - LEVEL_ALPHA) + cellBrightness * LEVEL_ALPHA
                }
            } else if (!curHigh && cellBrightness < mid - contrast * 0.25f) {
                laneLow[l] = laneLow[l] * (1f - LEVEL_ALPHA) + cellBrightness * LEVEL_ALPHA
            }
            if (laneHigh[l] - laneLow[l] < minContrast) {
                return failAndReset("Lost optical signal contrast on stream $l")
            }

            laneGroupBits[l] = ((laneGroupBits[l] shl 1) or (if (curHigh) 1 else 0)) and 0x1F
        }
        diagHead = (diagSlot + 1) % DIAG_CELL_RING_SIZE
        if (diagCount < DIAG_CELL_RING_SIZE) diagCount++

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
            return failAndReset("$n-stream Direct-NRZ cell timing overrun")
        }

        recordSampleForCurrentCell(timestampNs, laneValues)
        saveLastFrame(timestampNs, laneValues)

        groupBitCount++
        if (groupBitCount < DiscoveryProtocol.CELLS_PER_GROUP) {
            return ParallelLaneEvent.None
        }

        val decodedSymbols = IntArray(n)
        for (l in 0 until n) {
            val code5 = laneGroupBits[l]
            val sym = FourBFiveB.decodeGroup(code5)
            if (sym == FourBFiveB.INVALID_GROUP) {
                return failAndReset(
                    String.format(
                        Locale.US,
                        "Invalid 4B/5B group 0x%02X on stream %d",
                        code5,
                        l,
                    ),
                    failedLane = l,
                )
            }
            decodedSymbols[l] = sym
        }
        laneGroupBits.fill(0)
        groupBitCount = 0
        groupsDecoded++

        return ParallelLaneEvent.GroupDecoded(
            nibbles = decodedSymbols,
            timestampNs = timestampNs,
            groupIndex = groupsDecoded,
        )
    }

    fun reset() {
        active = false
        cellStartNs = 0L
        lastTransitionNs = 0L
        lanePhaseOffsetNs.fill(0L)
        hasLastFrame = false
        lastFrameTs = 0L
        lastFrameVals.fill(0f)
        laneLow.fill(0f)
        laneHigh.fill(1f)
        laneAwaitingHigh.fill(false)
        prevLaneHigh.fill(false)
        pllLaneHigh.fill(false)
        pllInitialized = false
        resetCellAccumulator()
        laneGroupBits.fill(0)
        groupBitCount = 0
        groupsDecoded = 0L
        diagHead = 0
        diagCount = 0
        frameDiagHead = 0
        frameDiagCount = 0
    }

    private fun failAndReset(reason: String, failedLane: Int = -1): ParallelLaneEvent.Failed {
        lastDiagTrace = buildDiagTrace(failedLane)
        reset()
        return ParallelLaneEvent.Failed(reason)
    }

    private fun buildDiagTrace(failedLane: Int = -1): String {
        val sb = StringBuilder(280)
        sb.append("grp=").append(groupsDecoded).append(" bit=").append(groupBitCount)
        val shownLanes = minOf(laneCount, 4)
        val start = if (diagCount == DIAG_CELL_RING_SIZE) diagHead else 0
        fun appendLane(l: Int) {
            val lo = (laneLow[l] * 100f).toInt()
            val hi = (laneHigh[l] * 100f).toInt()
            val mid = ((laneLow[l] + laneHigh[l]) * 50f).toInt()
            val pOffMs = (lanePhaseOffsetNs[l] / 1_000_000L).toInt()
            sb.append(" L").append(l).append('[').append(lo).append('/').append(mid).append('/').append(hi)
            if (laneAwaitingHigh[l]) sb.append('*')
            sb.append(" p=").append(pOffMs).append("ms]:")
            if (l < DIAG_MAX_LANES) {
                for (k in 0 until diagCount) {
                    if (k > 0) sb.append(',')
                    val idx = (start + k) % DIAG_CELL_RING_SIZE
                    sb.append(if (diagBits[l][idx]) '1' else '0').append(':').append(diagVals[l][idx])
                }
            }
        }
        for (l in 0 until shownLanes) appendLane(l)
        if (failedLane in shownLanes until laneCount) appendLane(failedLane)
        if (frameDiagCount > 0) {
            sb.append(" F[")
            val fStart = if (frameDiagCount == DIAG_FRAME_RING_SIZE) frameDiagHead else 0
            for (k in 0 until frameDiagCount) {
                if (k > 0) sb.append(' ')
                val idx = (fStart + k) % DIAG_FRAME_RING_SIZE
                sb.append(frameDiagOffMs[idx]).append(':').append(frameDiagL0[idx])
                if (laneCount >= 2) sb.append('/').append(frameDiagL1[idx])
            }
            sb.append(']')
        }
        return sb.toString()
    }

    private fun saveLastFrame(timestampNs: Long, laneValues: FloatArray) {
        hasLastFrame = true
        lastFrameTs = timestampNs
        for (l in 0 until laneCount) {
            lastFrameVals[l] = laneValues[l].coerceIn(0f, 1f)
        }
    }

    private fun resetCellAccumulator() {
        interiorSum.fill(0f)
        interiorCount.fill(0)
        closestDistToCenter.fill(Long.MAX_VALUE)
        closestSampleVals.fill(0f)
        cellHasSample.fill(false)
    }

    private fun recordSampleForCurrentCell(timestampNs: Long, laneValues: FloatArray) {
        for (l in 0 until laneCount) {
            recordLaneSample(l, timestampNs, laneValues[l].coerceIn(0f, 1f))
        }
    }

    private fun recordLaneSample(lane: Int, timestampNs: Long, value: Float) {
        val adjOffset = (timestampNs - cellStartNs) - lanePhaseOffsetNs[lane]
        val center = cellPeriodNs / 2L
        val distToCenter = abs(adjOffset - center)
        val shouldReplace = if (!cellHasSample[lane]) {
            true
        } else {
            val contrast = (laneHigh[lane] - laneLow[lane]).coerceAtLeast(minContrast)
            val mid = (laneLow[lane] + laneHigh[lane]) * 0.5f
            val newCertainty = abs(value - mid)
            val oldCertainty = abs(closestSampleVals[lane] - mid)
            val transitionZone = contrast * TRANSITION_CERTAINTY_FRAC
            val edgeTieMarginNs = (cellPeriodNs * 14L) / 100L
            when {
                oldCertainty < transitionZone && newCertainty > oldCertainty &&
                    distToCenter <= closestDistToCenter[lane] + edgeTieMarginNs -> true
                newCertainty < transitionZone && oldCertainty >= transitionZone &&
                    closestDistToCenter[lane] <= distToCenter + edgeTieMarginNs -> false
                else -> distToCenter < closestDistToCenter[lane]
            }
        }
        if (shouldReplace) {
            closestDistToCenter[lane] = distToCenter
            closestSampleVals[lane] = value
            cellHasSample[lane] = true
        }
        val interiorLo = (cellPeriodNs * 30L) / 100L
        val interiorHi = (cellPeriodNs * 70L) / 100L
        if (adjOffset in interiorLo..interiorHi) {
            interiorSum[lane] += value
            interiorCount[lane]++
        }
    }

    private fun readAccumulatedLaneBrightness(lane: Int): Float =
        if (interiorCount[lane] > 0) interiorSum[lane] / interiorCount[lane] else closestSampleVals[lane]

    private fun detectLanePllTransition(
        lane: Int,
        timestampNs: Long,
        curVal: Float,
        prevTs: Long,
        prevVal: Float,
    ): Long? {
        val contrast = (laneHigh[lane] - laneLow[lane]).coerceAtLeast(minContrast)
        val mid = (laneLow[lane] + laneHigh[lane]) * 0.5f
        val hyst = contrast * PLL_HYSTERESIS_FRAC
        val hiThr = mid + hyst
        val loThr = mid - hyst

        if (!pllInitialized) {
            pllLaneHigh[lane] = curVal >= mid
            return null
        }

        val nextHigh = when {
            curVal >= hiThr -> true
            curVal <= loThr -> false
            else -> pllLaneHigh[lane]
        }
        if (nextHigh == pllLaneHigh[lane]) return null

        pllLaneHigh[lane] = nextHigh
        val dv = curVal - prevVal
        val alpha = if (abs(dv) > 1e-4f) {
            ((mid - prevVal) / dv).coerceIn(0f, 1f)
        } else {
            0.5f
        }
        return prevTs + ((timestampNs - prevTs) * alpha).toLong()
    }

    private fun computePhaseErrorNs(
        edgeTs: Long,
        prevTs: Long,
        curTs: Long,
        refStartNs: Long,
    ): Long? {
        val frameDt = curTs - prevTs
        if (frameDt > cellPeriodNs / 2L) {
            // Low-FPS (e.g. 30 fps, frameDt = 33.3 ms): a single 2-frame transition has ±frameDt/2
            // (±16.7 ms) quantization uncertainty, nearly matching the ±18 ms capture gate. A fixed
            // gate becomes asymmetric as soon as cellStartNs has a few ms of offset, accepting only
            // early-quantized edges and ratcheting cellStartNs further off. Instead, check whether
            // a predicted cell boundary already falls inside the observed transition bracket
            // [prevTs, curTs]: if so, the observation is fully consistent with zero error; otherwise
            // nudge only by the residual outside the bracket toward the closer boundary.
            if (frameDt >= cellPeriodNs) return null
            val relPrev = prevTs - refStartNs
            val modPrev = ((relPrev % cellPeriodNs) + cellPeriodNs) % cellPeriodNs
            if (modPrev == 0L) return null
            val nextBoundary = prevTs + (cellPeriodNs - modPrev)
            if (nextBoundary <= curTs) return null
            val dLo = modPrev
            val dHi = nextBoundary - curTs
            val gap = cellPeriodNs - frameDt
            val residual = if (dLo <= dHi) dLo else -dHi
            val maxResidual = (gap * 42L) / 100L
            return if (abs(residual) <= maxResidual) residual else null
        }

        val rel = edgeTs - refStartNs
        val mod = ((rel % cellPeriodNs) + cellPeriodNs) % cellPeriodNs
        val phaseErr = if (mod <= cellPeriodNs / 2L) mod else mod - cellPeriodNs
        val maxCaptureErr = (cellPeriodNs * 36L) / 100L
        return if (abs(phaseErr) <= maxCaptureErr) phaseErr else null
    }

    companion object {
        private const val DEFAULT_MIN_CONTRAST = 0.08f
        private const val PLL_HYSTERESIS_FRAC = 0.14f
        private const val TRANSITION_CERTAINTY_FRAC = 0.28f
        private const val LEVEL_ALPHA = 0.06f
        private const val DIAG_MAX_LANES = 12
        private const val DIAG_CELL_RING_SIZE = 10
        private const val DIAG_FRAME_RING_SIZE = 18
    }
}
