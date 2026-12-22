package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

import com.dogecoding.android_embedded.inertia.components.smoke_signals.ReceiverStatus
import com.dogecoding.android_embedded.inertia.components.smoke_signals.ScannerEventKind
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BitOrderMode
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.DetectedBitDirection
import java.util.Locale

/**
 * Coordinates Layer-1 packet framing and Fletcher-16 verification across both:
 * - **1-Lane (`0x00`) monochrome** payloads (nibble-by-nibble via shared [OpticalPacketFramer])
 * - **Multi-lane / RGB parallel** payloads (dual-orientation `FORWARD` + `REVERSED`
 *   [CandidateDirectionFramer] tracks driven by [ParallelLaneDecoder]).
 */
internal class PayloadDecodeCoordinator(
    packetFramer: PacketFramer,
    private val parallelLaneDecoder: ParallelLaneDecoder,
    private val clockNowEpochMs: () -> Long,
    private val isDebugLoggingEnabled: () -> Boolean,
    private val onDebugLog: (String) -> Unit,
) {
    private val forwardLane = CandidateDirectionFramer(
        direction = DetectedBitDirection.FORWARD,
        packetFramer = packetFramer,
    )
    private val reversedLane = CandidateDirectionFramer(
        direction = DetectedBitDirection.REVERSED,
        packetFramer = OpticalPacketFramer(),
    )

    // 1-lane (0x00) uses the exact same common Layer 1 OpticalPacketFramer.
    private val monochromeFramer = OpticalPacketFramer()
    private var monoStatus: ReceiverStatus = ReceiverStatus.ARMED
    var monochromeBytesReceived: Int = 0
        private set
    var monochromeExpectedBytes: Int? = null
        private set
    var monochromeSymbolsReceived: Int = 0
        private set
    private var monoByteTicks: Long = 0L
    private var monoPendingHighNibble: Int = -1
    private var monoLastError: String? = null
    private val monoRecentBytes: ArrayDeque<String> = ArrayDeque(CandidateDirectionFramer.MAX_RECENT_HEX_BYTES)

    fun resetMonochromeState(clearRecent: Boolean = false) {
        monochromeFramer.reset()
        monoStatus = ReceiverStatus.ARMED
        monochromeBytesReceived = 0
        monochromeExpectedBytes = null
        monochromeSymbolsReceived = 0
        monoPendingHighNibble = -1
        monoLastError = null
        if (clearRecent) {
            monoByteTicks = 0L
            monoRecentBytes.clear()
        }
    }

    fun setMonochromeSignalDetected() {
        monoStatus = ReceiverStatus.SIGNAL_DETECTED
    }

    fun resetParallelLanes(
        channelsPerRegion: Int = 1,
        clearRecent: Boolean = false,
    ) {
        forwardLane.reset(channelsPerRegion = channelsPerRegion, clearRecent = clearRecent)
        reversedLane.reset(channelsPerRegion = channelsPerRegion, clearRecent = clearRecent)
    }

    fun resetAll(clearRecent: Boolean = false) {
        resetMonochromeState(clearRecent = clearRecent)
        resetParallelLanes(channelsPerRegion = 1, clearRecent = clearRecent)
    }

    fun clearLastErrors() {
        monoLastError = null
        forwardLane.lastError = null
        reversedLane.lastError = null
    }

    fun totalTicks(): Long = maxOf(monoByteTicks, parallelLaneDecoder.groupsDecoded)

    fun monochromeRecentHexBytes(): List<String> = monoRecentBytes.toList()

    fun forwardLaneSnapshot(): LaneDebugSnapshot = forwardLane.toSnapshot()

    fun reversedLaneSnapshot(): LaneDebugSnapshot = reversedLane.toSnapshot()

    fun symbolsReceivedInBurst(
        stage: DiscoveryStage,
        bitOrderMode: BitOrderMode,
        activeProfile: OpticalProfile?,
    ): Int = when (stage) {
        DiscoveryStage.PAYLOAD_MONOCHROME -> monochromeSymbolsReceived
        DiscoveryStage.PAYLOAD_PARALLEL -> {
            val streamCount = activeProfile?.streamCount ?: 1
            val singleRegion = activeProfile?.laneCount == 1
            val primaryLane = if (singleRegion) {
                forwardLane
            } else {
                CandidateDirectionFramer.selectPrimaryLane(bitOrderMode, forwardLane, reversedLane)
            }
            (primaryLane.groupsDecoded * streamCount.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        else -> 0
    }

    fun onMonochromeSymbol(
        symbol: Int,
        discoveryBrightness: Float,
        onAbort: (reason: String, kind: ScannerEventKind, title: String) -> Unit,
    ): CapturedOpticalPacket? {
        if (symbol in 0..15) {
            monochromeSymbolsReceived++
            if (monoPendingHighNibble < 0) {
                monoPendingHighNibble = symbol
            } else {
                val b = ((monoPendingHighNibble shl 4) or symbol).toByte()
                monoPendingHighNibble = -1
                monoByteTicks++
                recordMonoByte(b)
                if (isDebugLoggingEnabled()) {
                    onDebugLog(
                        String.format(
                            Locale.US,
                            "1L byte#%d = 0x%02X (agg=%.3f)",
                            monoByteTicks,
                            b.toInt() and 0xFF,
                            discoveryBrightness,
                        ),
                    )
                }
            }
        }
        return stepMonochromeFramer(symbol, onAbort)
    }

    fun stepParallelPayload(
        frameTimestampNs: Long,
        laneValues: FloatArray,
        profile: OpticalProfile,
        bitOrderMode: BitOrderMode,
        onAbort: (reason: String, kind: ScannerEventKind, title: String, diagTrace: String?) -> Unit,
    ): Pair<DetectedBitDirection?, CapturedOpticalPacket>? {
        val singleRegion = profile.laneCount == 1
        return when (val ev = parallelLaneDecoder.process(frameTimestampNs, laneValues)) {
            ParallelLaneEvent.None -> null

            is ParallelLaneEvent.Failed -> {
                val fwdCap = forwardLane.captured
                val revCap = reversedLane.captured
                when {
                    fwdCap != null && revCap == null -> (if (singleRegion) null else DetectedBitDirection.FORWARD) to fwdCap
                    revCap != null && fwdCap == null -> DetectedBitDirection.REVERSED to revCap
                    else -> {
                        onAbort(
                            ev.reason,
                            ScannerEventKind.FRAME_FAILED,
                            "${profile.label} Decode Failed",
                            parallelLaneDecoder.lastDiagTrace,
                        )
                        null
                    }
                }
            }

            is ParallelLaneEvent.GroupDecoded -> {
                val n = ev.nibbles
                if (isDebugLoggingEnabled()) {
                    val previewNibs = n.take(8).joinToString(",") {
                        if (it == FourBFiveB.TERMINATE_SYMBOL) "T" else "%X".format(Locale.US, it)
                    }
                    val suffix = if (n.size > 8) ",..." else ""
                    onDebugLog("${profile.label} grp#${ev.groupIndex} syms=[$previewNibs$suffix]")
                }

                val fwdEnabled = singleRegion || bitOrderMode == BitOrderMode.AUTO || bitOrderMode == BitOrderMode.FORWARD
                val revEnabled = !singleRegion && (bitOrderMode == BitOrderMode.AUTO || bitOrderMode == BitOrderMode.REVERSED)

                if (fwdEnabled && !forwardLane.failedInBurst && forwardLane.captured == null) {
                    forwardLane.groupsDecoded = ev.groupIndex
                    stepDirectionGroup(
                        lane = forwardLane,
                        symbols = n,
                        reversed = false,
                        profile = profile,
                        direction = if (singleRegion) null else DetectedBitDirection.FORWARD,
                    )
                }

                if (revEnabled && !reversedLane.failedInBurst && reversedLane.captured == null) {
                    reversedLane.groupsDecoded = ev.groupIndex
                    stepDirectionGroup(
                        lane = reversedLane,
                        symbols = n,
                        reversed = true,
                        profile = profile,
                        direction = DetectedBitDirection.REVERSED,
                    )
                }

                val fwdCap = forwardLane.captured
                val revCap = reversedLane.captured

                if (fwdCap != null && revCap != null) {
                    return if (fwdCap.rawFrameBytes.contentEquals(revCap.rawFrameBytes)) {
                        DetectedBitDirection.FORWARD to fwdCap
                    } else {
                        onAbort(
                            "Ambiguous strip orientation: forward and reversed lanes produced differing CRC-valid packets",
                            ScannerEventKind.FRAME_FAILED,
                            "Ambiguous Packet",
                            null,
                        )
                        null
                    }
                }

                if (fwdCap != null) {
                    return (if (singleRegion) null else DetectedBitDirection.FORWARD) to fwdCap
                }
                if (revCap != null) {
                    return DetectedBitDirection.REVERSED to revCap
                }

                val fwdFailed = fwdEnabled && forwardLane.failedInBurst
                val revFailed = revEnabled && reversedLane.failedInBurst
                val allEnabledFailed = (!fwdEnabled || fwdFailed) && (!revEnabled || revFailed)

                if (allEnabledFailed) {
                    val failedLane = when {
                        fwdFailed && forwardLane.failedDueToCrc -> forwardLane
                        revFailed && reversedLane.failedDueToCrc -> reversedLane
                        fwdFailed -> forwardLane
                        else -> reversedLane
                    }
                    val reason = failedLane.lastError ?: "${profile.label} decode failed"
                    val isCrc = failedLane.failedDueToCrc
                    onAbort(
                        reason,
                        if (isCrc) ScannerEventKind.CRC_FAILED else ScannerEventKind.FRAME_FAILED,
                        if (isCrc) "CRC Failed" else "Decode Failed",
                        null,
                    )
                }
                null
            }
        }
    }

    fun computeHudStatus(
        stage: DiscoveryStage,
        bitOrderMode: BitOrderMode,
        activeProfile: OpticalProfile?,
        pipelineStatusStickyError: Boolean,
        pipelineLastError: String?,
        lastCaptureIdleActive: Boolean,
        lastCapturedDirection: DetectedBitDirection?,
    ): HudStatusTuple = when (stage) {
        DiscoveryStage.SEEK_DISCOVERY -> {
            val defaultDir = when (bitOrderMode) {
                BitOrderMode.FORWARD -> DetectedBitDirection.FORWARD
                BitOrderMode.REVERSED -> DetectedBitDirection.REVERSED
                BitOrderMode.AUTO -> null
            }
            when {
                pipelineStatusStickyError -> HudStatusTuple(
                    status = ReceiverStatus.ERROR,
                    activeDirection = defaultDir,
                    bytesReceived = 0,
                    expectedBytes = null,
                    lastError = pipelineLastError,
                )
                lastCaptureIdleActive -> HudStatusTuple(
                    status = ReceiverStatus.CAPTURED,
                    activeDirection = lastCapturedDirection,
                    bytesReceived = 0,
                    expectedBytes = null,
                    lastError = pipelineLastError,
                )
                else -> HudStatusTuple(
                    status = ReceiverStatus.ARMED,
                    activeDirection = defaultDir,
                    bytesReceived = 0,
                    expectedBytes = null,
                    lastError = pipelineLastError,
                )
            }
        }

        DiscoveryStage.TRAINING,
        DiscoveryStage.READING_DESCRIPTOR,
        DiscoveryStage.PAYLOAD_GUARD,
        -> HudStatusTuple(
            status = ReceiverStatus.SIGNAL_DETECTED,
            activeDirection = null,
            bytesReceived = 0,
            expectedBytes = null,
            lastError = null,
        )

        DiscoveryStage.PAYLOAD_MONOCHROME -> HudStatusTuple(
            status = if (monoStatus == ReceiverStatus.RECEIVING) ReceiverStatus.RECEIVING else ReceiverStatus.SIGNAL_DETECTED,
            activeDirection = null,
            bytesReceived = monochromeBytesReceived,
            expectedBytes = monochromeExpectedBytes,
            lastError = monoLastError,
        )

        DiscoveryStage.PAYLOAD_PARALLEL -> {
            val singleRegion = activeProfile?.laneCount == 1
            val primaryLane = if (singleRegion) {
                forwardLane
            } else {
                CandidateDirectionFramer.selectPrimaryLane(bitOrderMode, forwardLane, reversedLane)
            }
            val effectiveDirection = if (singleRegion) {
                null
            } else {
                when (bitOrderMode) {
                    BitOrderMode.FORWARD -> DetectedBitDirection.FORWARD
                    BitOrderMode.REVERSED -> DetectedBitDirection.REVERSED
                    BitOrderMode.AUTO -> when (primaryLane.status) {
                        ReceiverStatus.SIGNAL_DETECTED,
                        ReceiverStatus.RECEIVING,
                        ReceiverStatus.CAPTURED,
                        -> primaryLane.direction
                        else -> null
                    }
                }
            }
            val effectiveStatus = if (primaryLane.status == ReceiverStatus.RECEIVING) {
                ReceiverStatus.RECEIVING
            } else {
                ReceiverStatus.SIGNAL_DETECTED
            }
            HudStatusTuple(
                status = effectiveStatus,
                activeDirection = effectiveDirection,
                bytesReceived = primaryLane.bytesReceived,
                expectedBytes = primaryLane.expectedBytes,
                lastError = primaryLane.lastError,
            )
        }
    }

    private fun recordMonoByte(value: Byte) {
        if (monoRecentBytes.size >= CandidateDirectionFramer.MAX_RECENT_HEX_BYTES) {
            monoRecentBytes.removeFirst()
        }
        monoRecentBytes.addLast("%02X".format(Locale.US, value.toInt() and 0xFF))
    }

    private fun stepMonochromeFramer(
        symbol: Int,
        onAbort: (reason: String, kind: ScannerEventKind, title: String) -> Unit,
    ): CapturedOpticalPacket? {
        return when (val event = monochromeFramer.onSymbol(symbol)) {
            FramerEvent.WaitingForData -> {
                monoStatus = ReceiverStatus.SIGNAL_DETECTED
                monochromeBytesReceived = 0
                monochromeExpectedBytes = null
                null
            }

            is FramerEvent.Receiving -> {
                monoStatus = ReceiverStatus.RECEIVING
                monochromeBytesReceived = event.bytesReceived
                monochromeExpectedBytes = event.expectedBytes
                monoLastError = null
                null
            }

            is FramerEvent.FrameError -> {
                onAbort(
                    "1-Lane ${event.reason}",
                    ScannerEventKind.FRAME_FAILED,
                    "Decode Failed",
                )
                null
            }

            is FramerEvent.PacketComplete -> {
                when (
                    val outcome = parseCommonPacket(
                        label = "1-Lane",
                        event = event,
                        profile = OpticalProfile.LANES_1,
                        direction = null,
                    )
                ) {
                    is PacketParseOutcome.Captured -> outcome.packet
                    is PacketParseOutcome.Rejected -> {
                        onAbort(
                            outcome.reason,
                            if (outcome.isCrcError) ScannerEventKind.CRC_FAILED else ScannerEventKind.FRAME_FAILED,
                            if (outcome.isCrcError) "CRC Failed" else "Packet Invalid",
                        )
                        null
                    }
                }
            }
        }
    }

    private fun stepDirectionGroup(
        lane: CandidateDirectionFramer,
        symbols: IntArray,
        reversed: Boolean,
        profile: OpticalProfile,
        direction: DetectedBitDirection?,
    ) {
        when (
            val event = lane.packetFramer.onGroupSymbols(
                symbols = symbols,
                reversed = reversed,
                channelsPerRegion = lane.channelsPerRegion,
                onByteAssembled = { lane.recordByte(it) },
            )
        ) {
            FramerEvent.WaitingForData -> {
                if (lane.status != ReceiverStatus.ERROR) {
                    lane.status = ReceiverStatus.ARMED
                }
                lane.bytesReceived = 0
                lane.expectedBytes = null
            }

            is FramerEvent.Receiving -> {
                lane.status = ReceiverStatus.RECEIVING
                lane.bytesReceived = event.bytesReceived
                lane.expectedBytes = event.expectedBytes
                lane.lastError = null
            }

            is FramerEvent.FrameError -> {
                lane.status = ReceiverStatus.ERROR
                lane.bytesReceived = 0
                lane.expectedBytes = null
                lane.lastError = event.reason
                lane.failedInBurst = true
                if (isDebugLoggingEnabled()) {
                    onDebugLog("${lane.direction.label} FRAME_ERROR: ${event.reason}")
                }
            }

            is FramerEvent.PacketComplete -> {
                when (
                    val outcome = parseCommonPacket(
                        label = lane.direction.label,
                        event = event,
                        profile = profile,
                        direction = direction,
                    )
                ) {
                    is PacketParseOutcome.Captured -> {
                        lane.status = ReceiverStatus.CAPTURED
                        lane.bytesReceived = 0
                        lane.expectedBytes = null
                        lane.lastError = null
                        lane.captured = outcome.packet
                    }

                    is PacketParseOutcome.Rejected -> {
                        lane.status = ReceiverStatus.ERROR
                        lane.bytesReceived = 0
                        lane.expectedBytes = null
                        lane.lastError = outcome.reason
                        lane.failedInBurst = true
                        lane.failedDueToCrc = outcome.isCrcError
                    }
                }
            }
        }
    }

    private fun parseCommonPacket(
        label: String,
        event: FramerEvent.PacketComplete,
        profile: OpticalProfile,
        direction: DetectedBitDirection?,
    ): PacketParseOutcome {
        if (!event.linkCrcValid) {
            if (isDebugLoggingEnabled()) {
                onDebugLog("$label CRC_FAIL payload=${event.payloadBytes.size} B")
            }
            return PacketParseOutcome.Rejected(
                reason = "$label: Optical Fletcher-16 mismatch (${event.payloadBytes.size} B payload) — reacquiring discovery",
                isCrcError = true,
            )
        }

        val packet = CapturedOpticalPacket(
            payloadBytes = event.payloadBytes,
            rawFrameBytes = event.rawFrameBytes,
            profile = profile,
            direction = direction,
            linkCrcValid = true,
            capturedAtEpochMs = clockNowEpochMs(),
        )
        return PacketParseOutcome.Captured(packet)
    }
}
