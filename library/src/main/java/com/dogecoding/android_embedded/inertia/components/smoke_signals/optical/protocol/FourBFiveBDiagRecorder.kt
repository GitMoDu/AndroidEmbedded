package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

/**
 * Allocation-light diagnostic recorder for [FourBFiveBDecoder] capturing the discovery cell trace
 * and a rolling ring buffer of recent monochrome payload cells for failure diagnostics.
 */
internal class FourBFiveBDiagRecorder {
    private val diagBuf = StringBuilder(256)
    private var diagCellCount = 0

    private val payDiagBit = BooleanArray(PAYLOAD_DIAG_RING_SIZE)
    private val payDiagVal = IntArray(PAYLOAD_DIAG_RING_SIZE)
    private val payDiagMid = IntArray(PAYLOAD_DIAG_RING_SIZE)
    private val payDiagMiss = BooleanArray(PAYLOAD_DIAG_RING_SIZE)
    private val payDiagNudge = IntArray(PAYLOAD_DIAG_RING_SIZE)
    private var payDiagHead = 0
    private var payDiagCount = 0

    fun recordTrainingLock(edgesMatched: Int, offsetMs: Long, postRiseActive: Boolean) {
        diagBuf.setLength(0)
        diagCellCount = 0
        diagBuf.append("T(e=").append(edgesMatched)
            .append(",off=").append(offsetMs)
            .append("ms,pr=").append(if (postRiseActive) 1 else 0)
            .append(") ")
    }

    fun recordDiscoveryCell(decision: CellSampleDecision) {
        if (diagCellCount >= MAX_DISCOVERY_DIAG_CELLS) return
        diagCellCount++
        diagBuf.append(if (decision.bit) '1' else '0')
            .append(':')
            .append((decision.cellBrightness * 100f).toInt())
            .append('/')
            .append((decision.mid * 100f).toInt())
        if (decision.missedCenter) diagBuf.append('!')
        if (decision.pendingPllNudgeNs != 0L) {
            diagBuf.append('~').append(decision.pendingPllNudgeNs / 1_000_000L)
        }
        diagBuf.append(' ')
    }

    fun recordVersionMarker(version: Int) {
        diagBuf.append("|V").append(version).append(' ')
    }

    fun recordPayloadCell(decision: CellSampleDecision) {
        val idx = payDiagHead
        payDiagBit[idx] = decision.bit
        payDiagVal[idx] = (decision.cellBrightness * 100f).toInt()
        payDiagMid[idx] = (decision.mid * 100f).toInt()
        payDiagMiss[idx] = decision.missedCenter
        payDiagNudge[idx] = if (decision.pendingPllNudgeNs != 0L) {
            (decision.pendingPllNudgeNs / 1_000_000L).toInt()
        } else {
            Int.MIN_VALUE
        }
        payDiagHead = (idx + 1) % PAYLOAD_DIAG_RING_SIZE
        if (payDiagCount < PAYLOAD_DIAG_RING_SIZE) payDiagCount++
    }

    fun resetPayloadRing() {
        payDiagHead = 0
        payDiagCount = 0
    }

    fun formatFailureTrace(
        stateName: String,
        includePayloadTail: Boolean,
        lowLevel: Float,
        highLevel: Float,
        decodedVersion: Int,
        versionHoldCount: Int,
        groupBits: Int,
        groupBitCount: Int,
    ): String {
        val payTail = if (includePayloadTail && payDiagCount > 0) {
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
        return "st=$stateName lo=${"%.2f".format(lowLevel)} hi=${"%.2f".format(highLevel)} " +
            "v=$decodedVersion hold=$versionHoldCount grp=${groupBits.toString(2).padStart(groupBitCount, '0')}/$groupBitCount " +
            "trace=[$diagBuf$payTail]"
    }

    fun reset() {
        diagBuf.setLength(0)
        diagCellCount = 0
        payDiagHead = 0
        payDiagCount = 0
    }

    companion object {
        private const val MAX_DISCOVERY_DIAG_CELLS = 32
        private const val PAYLOAD_DIAG_RING_SIZE = 20
    }
}
