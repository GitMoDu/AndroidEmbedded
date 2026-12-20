package com.dogecoding.android_embedded.micro_primitive.encoding

import com.dogecoding.android_embedded.micro_primitive.encoding.sleb.Sleb128
import com.dogecoding.android_embedded.micro_primitive.encoding.uleb.Uleb128
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class Leb128CodecTest {

    @Test
    fun uleb128_roundTripsEdgeValuesAndMatchesGoldenVectors() {
        assertThat(Uleb128.encode(0uL)).isEqualTo(byteArrayOf(0x00))
        assertThat(Uleb128.encode(127uL)).isEqualTo(byteArrayOf(0x7F))
        assertThat(Uleb128.encode(128uL)).isEqualTo(byteArrayOf(0x80.toByte(), 0x01))
        assertThat(Uleb128.encode(300uL)).isEqualTo(byteArrayOf(0xAC.toByte(), 0x02))
        assertThat(Uleb128.encode(29815uL)).isEqualTo(byteArrayOf(0xF7.toByte(), 0xE8.toByte(), 0x01))
        assertThat(Uleb128.encode(ULong.MAX_VALUE)).isEqualTo(
            byteArrayOf(
                0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
                0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x01,
            ),
        )

        val values = listOf(
            0uL, 1uL, 127uL, 128uL, 255uL, 16383uL, 16384uL,
            UInt.MAX_VALUE.toULong(), Long.MAX_VALUE.toULong(), ULong.MAX_VALUE,
        )
        for (v in values) {
            val encoded = Uleb128.encode(v)
            val decoded = Uleb128.decode(encoded)
            assertThat(decoded.isSuccess).isTrue()
            assertThat(decoded.length).isEqualTo(encoded.size)
            assertThat(decoded.value).isEqualTo(v)
        }
    }

    @Test
    fun uleb128_acceptsBoundedNonMinimalAndRejectsOverflowAndTruncation() {
        val nonMinimal = byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x00)
        val decoded = Uleb128.decode(nonMinimal)
        assertThat(decoded).isEqualTo(Uleb128.Result(Uleb128.Status.OK, 3, 0uL))

        // 10th byte with payload bit > 1 overflows 64 bits
        val overflowByte = byteArrayOf(
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(),
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x02,
        )
        assertThat(Uleb128.decode(overflowByte).code).isEqualTo(Uleb128.Status.OVERFLOW)

        // 11 bytes overflows even if bits are zero
        val tooLong = ByteArray(11) { if (it < 10) 0x80.toByte() else 0x00 }
        assertThat(Uleb128.decode(tooLong).code).isEqualTo(Uleb128.Status.OVERFLOW)

        assertThat(Uleb128.decode(byteArrayOf()).code).isEqualTo(Uleb128.Status.TRUNCATED)
        assertThat(Uleb128.decode(byteArrayOf(0x80.toByte())).code).isEqualTo(Uleb128.Status.TRUNCATED)

        val small = ByteArray(1)
        assertThat(Uleb128.encode(128uL, small).code).isEqualTo(Uleb128.Status.OUTPUT_TOO_SMALL)
    }

    @Test
    fun sleb128_roundTripsEdgeValuesAndMatchesGoldenVectors() {
        assertThat(Sleb128.encode(0L)).isEqualTo(byteArrayOf(0x00))
        assertThat(Sleb128.encode(63L)).isEqualTo(byteArrayOf(0x3F))
        assertThat(Sleb128.encode(64L)).isEqualTo(byteArrayOf(0xC0.toByte(), 0x00))
        assertThat(Sleb128.encode(-1L)).isEqualTo(byteArrayOf(0x7F))
        assertThat(Sleb128.encode(-64L)).isEqualTo(byteArrayOf(0x40))
        assertThat(Sleb128.encode(-65L)).isEqualTo(byteArrayOf(0xBF.toByte(), 0x7F))
        assertThat(Sleb128.encode(-125L)).isEqualTo(byteArrayOf(0x83.toByte(), 0x7F))
        assertThat(Sleb128.encode(-128L)).isEqualTo(byteArrayOf(0x80.toByte(), 0x7F))
        assertThat(Sleb128.encode(Long.MIN_VALUE)).isEqualTo(
            byteArrayOf(
                0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(),
                0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x7F,
            ),
        )
        assertThat(Sleb128.encode(Long.MAX_VALUE)).isEqualTo(
            byteArrayOf(
                0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
                0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x00,
            ),
        )

        val values = listOf(
            Long.MIN_VALUE, Long.MIN_VALUE + 1L, Int.MIN_VALUE.toLong(),
            -128L, -65L, -64L, -1L, 0L, 1L, 63L, 64L, 127L,
            Int.MAX_VALUE.toLong(), Long.MAX_VALUE - 1L, Long.MAX_VALUE,
        )
        for (v in values) {
            val encoded = Sleb128.encode(v)
            val decoded = Sleb128.decode(encoded)
            assertThat(decoded.isSuccess).isTrue()
            assertThat(decoded.length).isEqualTo(encoded.size)
            assertThat(decoded.value).isEqualTo(v)
        }
    }

    @Test
    fun sleb128_acceptsBoundedNonMinimalAndRejectsOverflowAndTruncation() {
        val nonMinimalNeg1 = byteArrayOf(0xFF.toByte(), 0x7F)
        assertThat(Sleb128.decode(nonMinimalNeg1)).isEqualTo(Sleb128.Result(Sleb128.Status.OK, 2, -1L))

        // 10th byte with invalid sign-extension bits (e.g. 0x01 has sign bit=1 but unused bits=0)
        val badSignByte = byteArrayOf(
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(),
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x01,
        )
        assertThat(Sleb128.decode(badSignByte).code).isEqualTo(Sleb128.Status.OVERFLOW)

        val badPosByte = byteArrayOf(
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(),
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x7E,
        )
        assertThat(Sleb128.decode(badPosByte).code).isEqualTo(Sleb128.Status.OVERFLOW)

        assertThat(Sleb128.decode(byteArrayOf()).code).isEqualTo(Sleb128.Status.TRUNCATED)
        assertThat(Sleb128.decode(byteArrayOf(0x80.toByte())).code).isEqualTo(Sleb128.Status.TRUNCATED)

        val small = ByteArray(1)
        assertThat(Sleb128.encode(-65L, small).code).isEqualTo(Sleb128.Status.OUTPUT_TOO_SMALL)
    }
}
