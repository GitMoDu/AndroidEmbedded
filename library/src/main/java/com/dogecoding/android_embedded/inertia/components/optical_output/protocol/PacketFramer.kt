package com.dogecoding.android_embedded.inertia.components.optical_output.protocol

import com.dogecoding.android_embedded.inertia.components.core.checksum.Fletcher16

/**
 * Output of the optical Layer 1 packet framer.
 */
sealed interface FramerEvent {
    data object WaitingForData : FramerEvent

    data class Receiving(
        val bytesReceived: Int,
        val expectedBytes: Int? = null,
    ) : FramerEvent

    data class PacketComplete(
        val payloadBytes: ByteArray,
        val rawFrameBytes: ByteArray,
        val linkCrcValid: Boolean,
    ) : FramerEvent

    data class FrameError(
        val reason: String,
        val rawBytes: ByteArray,
    ) : FramerEvent
}

/**
 * Frames a `T`-terminated stream of 4B/5B symbols (`0..15` nibbles and `16 = T`) into validated
 * Layer 1 `[Opaque Payload][Fletcher-16 LE]` packets.
 */
interface PacketFramer {
    fun onSymbol(symbol: Int): FramerEvent
    fun onGroupSymbols(
        symbols: IntArray,
        reversed: Boolean = false,
        channelsPerRegion: Int = 1,
        onByteAssembled: ((Byte) -> Unit)? = null,
    ): FramerEvent

    fun onIdleTimeout(): FramerEvent
    fun reset()
}

/**
 * Wire-exact Layer 1 framer for `Inertia::Components::OpticalOutput` v1:
 * ```
 * [Opaque Payload (1..maxPayloadBytes)] [Fletcher-16 LE (2 B)] + T (00111)
 * ```
 *
 * - High nibble first per byte across streams (`group * streamCount + stream`).
 * - `T` must appear only as a contiguous suffix of the final group.
 * - Total data nibbles before `T` must be even and >= 6 (>= 1 payload byte + 2 checksum bytes).
 * - Fletcher-16 covers `payloadBytes[0 until N]` (seeded `s1 = 1, s2 = 0`, LE trailer).
 */
class OpticalPacketFramer(
    private val maxPayloadBytes: Int = 1024,
) : PacketFramer {

    private val frameBytes = ArrayList<Byte>(96)
    private var pendingHighNibble: Int = -1
    private var hasReceivedAnyData: Boolean = false

    override fun onSymbol(symbol: Int): FramerEvent {
        return when {
            symbol == FourBFiveB.TERMINATE_SYMBOL -> finalizeOnTerminate()
            symbol in 0..15 -> {
                val err = pushDataNibble(symbol, onByteAssembled = null)
                if (err != null) {
                    err
                } else {
                    FramerEvent.Receiving(bytesReceived = frameBytes.size, expectedBytes = null)
                }
            }
            else -> {
                val snapshot = frameBytes.toByteArray()
                reset()
                FramerEvent.FrameError(
                    reason = "Invalid 4B/5B symbol: $symbol",
                    rawBytes = snapshot,
                )
            }
        }
    }

    override fun onGroupSymbols(
        symbols: IntArray,
        reversed: Boolean,
        channelsPerRegion: Int,
        onByteAssembled: ((Byte) -> Unit)?,
    ): FramerEvent {
        val streamCount = symbols.size
        require(streamCount > 0 && streamCount % channelsPerRegion == 0) {
            "Stream count $streamCount not divisible by channelsPerRegion $channelsPerRegion"
        }
        val regionCount = streamCount / channelsPerRegion
        var sawTerminate = false

        for (logicalStream in 0 until streamCount) {
            val physIdx = if (reversed) {
                if (channelsPerRegion == 1) {
                    (streamCount - 1) - logicalStream
                } else {
                    val logicalRegion = logicalStream / channelsPerRegion
                    val ch = logicalStream % channelsPerRegion
                    (regionCount - 1 - logicalRegion) * channelsPerRegion + ch
                }
            } else {
                logicalStream
            }

            val sym = symbols[physIdx]
            if (sym == FourBFiveB.TERMINATE_SYMBOL) {
                sawTerminate = true
            } else if (sym in 0..15) {
                if (sawTerminate) {
                    val snapshot = frameBytes.toByteArray()
                    reset()
                    return FramerEvent.FrameError(
                        reason = "Non-contiguous T termination within final group",
                        rawBytes = snapshot,
                    )
                }
                val err = pushDataNibble(sym, onByteAssembled)
                if (err != null) return err
            } else {
                val snapshot = frameBytes.toByteArray()
                reset()
                return FramerEvent.FrameError(
                    reason = "Invalid 4B/5B symbol $sym in stream $logicalStream",
                    rawBytes = snapshot,
                )
            }
        }

        return if (sawTerminate) {
            finalizeOnTerminate()
        } else {
            FramerEvent.Receiving(bytesReceived = frameBytes.size, expectedBytes = null)
        }
    }

    override fun onIdleTimeout(): FramerEvent {
        if (!hasReceivedAnyData) {
            reset()
            return FramerEvent.WaitingForData
        }
        val snapshot = frameBytes.toByteArray()
        reset()
        return FramerEvent.FrameError(
            reason = "Optical burst ended before T termination (${snapshot.size} bytes received)",
            rawBytes = snapshot,
        )
    }

    override fun reset() {
        frameBytes.clear()
        pendingHighNibble = -1
        hasReceivedAnyData = false
    }

    private fun pushDataNibble(
        nibble: Int,
        onByteAssembled: ((Byte) -> Unit)?,
    ): FramerEvent.FrameError? {
        hasReceivedAnyData = true
        if (pendingHighNibble < 0) {
            pendingHighNibble = nibble
            return null
        }
        val byteVal = ((pendingHighNibble shl 4) or nibble).toByte()
        pendingHighNibble = -1
        if (frameBytes.size >= maxPayloadBytes + OpticalOutputProtocol.CHECKSUM_SIZE) {
            val snapshot = frameBytes.toByteArray()
            reset()
            return FramerEvent.FrameError(
                reason = "Optical payload exceeds maximum $maxPayloadBytes bytes",
                rawBytes = snapshot,
            )
        }
        frameBytes.add(byteVal)
        onByteAssembled?.invoke(byteVal)
        return null
    }

    private fun finalizeOnTerminate(): FramerEvent {
        val raw = frameBytes.toByteArray()
        val oddNibble = pendingHighNibble >= 0
        reset()

        if (oddNibble) {
            return FramerEvent.FrameError(
                reason = "Odd number of data nibbles before T termination",
                rawBytes = raw,
            )
        }
        if (raw.size < 1 + OpticalOutputProtocol.CHECKSUM_SIZE) {
            return FramerEvent.FrameError(
                reason = "Optical frame too short before T (${raw.size} B; minimum 3 B)",
                rawBytes = raw,
            )
        }

        val payloadLen = raw.size - OpticalOutputProtocol.CHECKSUM_SIZE
        val payload = raw.copyOf(payloadLen)
        val receivedChecksum = (raw[payloadLen].toInt() and 0xFF) or
            ((raw[payloadLen + 1].toInt() and 0xFF) shl 8)
        val computedChecksum = computeFletcher16(payload)

        return FramerEvent.PacketComplete(
            payloadBytes = payload,
            rawFrameBytes = raw,
            linkCrcValid = receivedChecksum == computedChecksum,
        )
    }

    companion object {
        const val CHECKSUM_SEED_S1: UShort = 1u
        const val CHECKSUM_SEED_S2: UShort = 0u

        fun computeFletcher16(unsignedByte: Int): Int {
            val fletcher = Fletcher16()
            fletcher.begin(s1 = CHECKSUM_SEED_S1, s2 = CHECKSUM_SEED_S2)
            fletcher.add(unsignedByte.toUByte())
            return fletcher.getFletcher().toInt() and 0xFFFF
        }

        fun computeFletcher16(
            data: ByteArray,
            offset: Int = 0,
            length: Int = data.size - offset,
        ): Int {
            return Fletcher16.compute(
                data = data,
                offset = offset,
                length = length,
                s1 = CHECKSUM_SEED_S1,
                s2 = CHECKSUM_SEED_S2,
            ).toInt() and 0xFFFF
        }
    }
}
