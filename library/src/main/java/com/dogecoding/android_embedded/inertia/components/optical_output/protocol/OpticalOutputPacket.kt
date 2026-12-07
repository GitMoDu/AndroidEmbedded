package com.dogecoding.android_embedded.inertia.components.optical_output.protocol

import com.dogecoding.android_embedded.inertia.components.optical_output.vision.DetectedBitDirection

/**
 * Mirrors `Inertia::Components::OpticalOutput::Protocol` (`src/Components/OpticalOutput/Model.h` & `Packet.h`).
 *
 * Layer 1 Generic Transport wire layout:
 * ```
 * [Opaque Payload (1..MaxPayloadBytes)] [Fletcher-16 LE (2 B)]
 * ```
 * Transmitted nibble-per-stream using DC-balanced Direct-NRZ 4B/5B and terminated by the
 * out-of-band `T` (`00111`) control symbol. Zero link-layer header bytes; payload schema belongs
 * entirely to higher layers.
 */
object OpticalOutputProtocol {
    const val VERSION: Int = 1
    const val CHECKSUM_SIZE: Int = 2
    const val CELLS_PER_GROUP: Int = 5
    const val CELL_PERIOD_US: Long = DiscoveryProtocol.CELL_PERIOD_US
    const val PAYLOAD_HANDOVER_US: Long = DiscoveryProtocol.PAYLOAD_HANDOVER_US
    const val TRAILING_PAUSE_US: Long = DiscoveryProtocol.TRAILING_PAUSE_US
    const val RECEIVER_IDLE_TIMEOUT_US: Long = DiscoveryProtocol.DATA_IDLE_TIMEOUT_US
    const val DEFAULT_MAX_PAYLOAD_BYTES: Int = 256

    /**
     * Builds the raw Layer 1 frame bytes `[payloadBytes][Fletcher-16 LE]` identical to C++
     * `Inertia::Components::OpticalOutput::Packet::Build`.
     */
    fun encodeFrameBytes(payloadBytes: ByteArray): ByteArray {
        require(payloadBytes.isNotEmpty()) { "OpticalOutput payload must be non-empty" }
        val checksum = OpticalPacketFramer.computeFletcher16(payloadBytes)
        val out = ByteArray(payloadBytes.size + CHECKSUM_SIZE)
        System.arraycopy(payloadBytes, 0, out, 0, payloadBytes.size)
        out[payloadBytes.size] = (checksum and 0xFF).toByte()
        out[payloadBytes.size + 1] = ((checksum ushr 8) and 0xFF).toByte()
        return out
    }
}

/**
 * Generic Layer 1 opaque packet captured by [OpticalReceiverPipeline].
 *
 * Carries the validated [payloadBytes] without interpreting any application-level schema.
 */
data class CapturedOpticalPacket(
    val payloadBytes: ByteArray,
    val rawFrameBytes: ByteArray,
    val profile: OpticalProfile = OpticalProfile.LANES_1,
    val direction: DetectedBitDirection? = null,
    val linkCrcValid: Boolean = true,
    val capturedAtEpochMs: Long = 0L,
) {
    val isValidPacket: Boolean
        get() = linkCrcValid

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CapturedOpticalPacket) return false
        return payloadBytes.contentEquals(other.payloadBytes) &&
            rawFrameBytes.contentEquals(other.rawFrameBytes) &&
            profile == other.profile &&
            direction == other.direction &&
            linkCrcValid == other.linkCrcValid &&
            capturedAtEpochMs == other.capturedAtEpochMs
    }

    override fun hashCode(): Int {
        var result = payloadBytes.contentHashCode()
        result = 31 * result + rawFrameBytes.contentHashCode()
        result = 31 * result + profile.hashCode()
        result = 31 * result + (direction?.hashCode() ?: 0)
        result = 31 * result + linkCrcValid.hashCode()
        result = 31 * result + capturedAtEpochMs.hashCode()
        return result
    }
}
