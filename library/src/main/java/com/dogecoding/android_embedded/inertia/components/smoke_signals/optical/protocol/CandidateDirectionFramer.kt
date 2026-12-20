package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

import com.dogecoding.android_embedded.inertia.components.smoke_signals.ReceiverStatus
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BitOrderMode
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.DetectedBitDirection
import java.util.Locale

/**
 * Tracks one orientation hypothesis (`FORWARD` or `REVERSED`) during parallel/RGB optical
 * payload decoding, holding its [PacketFramer], burst status, and recent byte trace.
 */
internal class CandidateDirectionFramer(
    val direction: DetectedBitDirection,
    val packetFramer: PacketFramer,
) {
    var channelsPerRegion: Int = 1
    var status: ReceiverStatus = ReceiverStatus.ARMED
    var groupsDecoded: Long = 0L
    var bytesReceived: Int = 0
    var expectedBytes: Int? = null
    var lastError: String? = null
    var failedInBurst: Boolean = false
    var failedDueToCrc: Boolean = false
    var captured: CapturedOpticalPacket? = null
    val recentBytes: ArrayDeque<String> = ArrayDeque(MAX_RECENT_HEX_BYTES)

    fun recordByte(value: Byte) {
        if (recentBytes.size >= MAX_RECENT_HEX_BYTES) {
            recentBytes.removeFirst()
        }
        recentBytes.addLast("%02X".format(Locale.US, value.toInt() and 0xFF))
    }

    fun reset(
        channelsPerRegion: Int = 1,
        clearRecent: Boolean = false,
    ) {
        packetFramer.reset()
        this.channelsPerRegion = channelsPerRegion
        status = ReceiverStatus.ARMED
        bytesReceived = 0
        expectedBytes = null
        lastError = null
        failedInBurst = false
        failedDueToCrc = false
        captured = null
        if (clearRecent) {
            groupsDecoded = 0L
            recentBytes.clear()
        }
    }

    fun toSnapshot(): LaneDebugSnapshot = LaneDebugSnapshot(
        direction = direction,
        status = status,
        groupsDecoded = groupsDecoded,
        bytesReceived = bytesReceived,
        expectedBytes = expectedBytes,
        recentHexBytes = recentBytes.toList(),
        lastError = lastError,
    )

    companion object {
        const val MAX_RECENT_HEX_BYTES = 40

        fun selectPrimaryLane(
            mode: BitOrderMode,
            forwardLane: CandidateDirectionFramer,
            reversedLane: CandidateDirectionFramer,
        ): CandidateDirectionFramer = when (mode) {
            BitOrderMode.FORWARD -> forwardLane
            BitOrderMode.REVERSED -> reversedLane
            BitOrderMode.AUTO -> {
                val fwdPriority = lanePriority(forwardLane.status)
                val revPriority = lanePriority(reversedLane.status)
                when {
                    fwdPriority > revPriority -> forwardLane
                    revPriority > fwdPriority -> reversedLane
                    forwardLane.bytesReceived >= reversedLane.bytesReceived -> forwardLane
                    else -> reversedLane
                }
            }
        }

        private fun lanePriority(status: ReceiverStatus): Int = when (status) {
            ReceiverStatus.CAPTURED -> 5
            ReceiverStatus.RECEIVING -> 4
            ReceiverStatus.SIGNAL_DETECTED -> 3
            ReceiverStatus.ERROR -> 2
            ReceiverStatus.ARMED -> 1
            ReceiverStatus.DISARMED -> 0
        }
    }
}
