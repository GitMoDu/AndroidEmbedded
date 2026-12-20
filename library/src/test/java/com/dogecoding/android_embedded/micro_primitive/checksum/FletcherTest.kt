package com.dogecoding.android_embedded.micro_primitive.checksum

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class FletcherTest {

    @Test
    fun fletcher32_emptySlice_returnsZero() {
        val result = Fletcher32.compute(ByteArray(0))
        assertThat(result).isEqualTo(0u)
    }

    @Test
    fun fletcher32_singleLittleEndianWord_matchesDefinition() {
        // Word = 0x0201 (lo=0x01, hi=0x02) -> s1 = 0x0201, s2 = 0x0201 -> 0x02010201
        val bytes = byteArrayOf(0x01, 0x02)
        val result = Fletcher32.compute(bytes)
        assertThat(result).isEqualTo(0x02010201u)
    }

    @Test
    fun fletcher32_oddByteLength_zeroPadsHighByteOfFinalWord() {
        // Word 0 = 0x0201, Word 1 = 0x0003 (odd trailing byte zero-padded in high byte)
        // s1: 0x0201 -> 0x0204; s2: 0x0201 -> 0x0405
        val bytes = byteArrayOf(0x01, 0x02, 0x03)
        val result = Fletcher32.compute(bytes)
        assertThat(result).isEqualTo(0x04050204u)
    }

    @Test
    fun fletcher32_streamingOddChunks_retainsPendingByteAndDigestIsNonDestructive() {
        val full = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)
        val oneShot = Fletcher32.compute(full)

        val streaming = Fletcher32()
        streaming.update(byteArrayOf(0x01))
        // Non-destructive digest snapshot over odd byte should not corrupt later streaming
        assertThat(streaming.digest()).isEqualTo(Fletcher32.compute(byteArrayOf(0x01)))

        val saved = streaming.getState()
        streaming.update(byteArrayOf(0x02, 0x03))
        assertThat(streaming.digest()).isEqualTo(Fletcher32.compute(byteArrayOf(0x01, 0x02, 0x03)))

        streaming.update(byteArrayOf(0x04, 0x05))
        assertThat(streaming.digest()).isEqualTo(oneShot)

        // Restoring saved state and feeding remaining bytes reproduces identical digest
        val restored = Fletcher32()
        restored.setState(saved)
        restored.update(byteArrayOf(0x02, 0x03, 0x04, 0x05))
        assertThat(restored.digest()).isEqualTo(oneShot)
    }

    @Test
    fun fletcher32_offsetAndLength_ignoresPrefixBytes() {
        val full = byteArrayOf(0xFF.toByte(), 0xEE.toByte(), 0xDD.toByte(), 0xCC.toByte(), 0x01, 0x02)
        val result = Fletcher32.compute(full, offset = 4, length = 2)
        assertThat(result).isEqualTo(0x02010201u)
    }

    @Test
    fun fletcher16_matchesKnownMicroPrimitiveVectorsAndSavedState() {
        assertThat(Fletcher16.compute(byteArrayOf(0x62))).isEqualTo(0x6262.toUShort())
        assertThat(Fletcher16.compute(byteArrayOf(0x01, 0x02))).isEqualTo(0x0403.toUShort())
        // MicroPrimitive GettingStarted README example: { 0x01, 0x02, 0x03 } -> 0x0A06
        assertThat(Fletcher16.compute(byteArrayOf(0x01, 0x02, 0x03))).isEqualTo(0x0A06.toUShort())

        val streaming = Fletcher16()
        streaming.update(byteArrayOf(0x01))
        val saved = streaming.getState()
        streaming.update(byteArrayOf(0x02, 0x03))
        assertThat(streaming.digest()).isEqualTo(0x0A06.toUShort())

        val restored = Fletcher16()
        restored.setState(saved)
        restored.update(byteArrayOf(0x02, 0x03))
        assertThat(restored.digest()).isEqualTo(0x0A06.toUShort())
    }
}
