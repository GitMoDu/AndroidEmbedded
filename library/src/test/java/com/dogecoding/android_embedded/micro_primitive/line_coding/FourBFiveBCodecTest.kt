package com.dogecoding.android_embedded.micro_primitive.line_coding

import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.FourBFiveB
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class FourBFiveBCodecTest {

    @Test
    fun standardCodebook_roundTripsAll16Nibbles() {
        for (nibble in 0..15) {
            val sym = FourBFiveBCodec.Standard.encodeNibble(nibble)
            assertThat(sym).isAtLeast(0)
            assertThat(sym).isAtMost(31)
            assertThat(FourBFiveBCodec.Standard.decodeSymbol(sym)).isEqualTo(nibble)
        }
        assertThat(FourBFiveBCodec.Standard.decodeSymbol(0)).isEqualTo(FourBFiveBCodebook.INVALID_SYMBOL)
        assertThat(FourBFiveBCodec.Standard.decodeSymbol(31)).isEqualTo(FourBFiveBCodebook.INVALID_SYMBOL)
    }

    @Test
    fun packedEncodeDecode_roundTripsAllTailRemainders() {
        val payloads = listOf(
            ByteArray(0),
            byteArrayOf(0x00),
            byteArrayOf(0x12, 0x34),
            byteArrayOf(0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte()),
            byteArrayOf(0x01, 0x23, 0x45, 0x67),
            byteArrayOf(0x01, 0x23, 0x45, 0x67, 0x89.toByte(), 0xAB.toByte(), 0xCD.toByte()),
        )
        for (codec in listOf(FourBFiveBCodec.Standard, FourBFiveB.codec)) {
            for (payload in payloads) {
                val encoded = codec.encode(payload)
                assertThat(encoded.size).isEqualTo(codec.getEncodedBufferSize(payload.size))
                assertThat(codec.decode(encoded)).isEqualTo(payload)
            }
        }
    }

    @Test
    fun decode_rejectsInvalidLengthInvalidSymbolAndNonZeroPadding() {
        // Length % 5 == 1 is impossible for whole payload bytes
        assertThat(FourBFiveBCodec.Standard.decode(byteArrayOf(0x00))).isNull()
        assertThat(FourBFiveBCodec.Standard.decode(ByteArray(6))).isNull()

        // Invalid symbol (0x0000 -> symbols 0, 0)
        assertThat(FourBFiveBCodec.Standard.decode(byteArrayOf(0x00, 0x00))).isNull()

        // Non-zero tail padding bit on a 1-byte (2 encoded bytes, 6 trailing pad bits) encoding
        val validOneByte = FourBFiveBCodec.Standard.encode(byteArrayOf(0x5A))
        assertThat(validOneByte.size).isEqualTo(2)
        val badPadding = validOneByte.copyOf()
        badPadding[1] = (badPadding[1].toInt() or 0x01).toByte()
        assertThat(FourBFiveBCodec.Standard.decode(badPadding)).isNull()
    }
}
