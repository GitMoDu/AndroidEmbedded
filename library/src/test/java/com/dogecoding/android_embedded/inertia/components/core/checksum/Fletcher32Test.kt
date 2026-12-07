package com.dogecoding.android_embedded.inertia.components.core.checksum

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class Fletcher32Test {

    @Test
    fun compute_emptySlice_returnsZero() {
        val result = Fletcher32.compute(ByteArray(0))
        assertThat(result).isEqualTo(0u)
    }

    @Test
    fun compute_singleLittleEndianWord_matchesFletcher32Definition() {
        // Word = 0x0201 (lo=0x01, hi=0x02) -> s1 = 0x0201, s2 = 0x0201 -> 0x02010201
        val bytes = byteArrayOf(0x01, 0x02)
        val result = Fletcher32.compute(bytes)
        assertThat(result).isEqualTo(0x02010201u)
    }

    @Test
    fun compute_oddByteLength_zeroPadsHighByteOfFinalWord() {
        // Word 0 = 0x0201, Word 1 = 0x0003 (odd trailing byte zero-padded in high byte)
        // s1: 0x0201 -> 0x0204; s2: 0x0201 -> 0x0405
        val bytes = byteArrayOf(0x01, 0x02, 0x03)
        val result = Fletcher32.compute(bytes)
        assertThat(result).isEqualTo(0x04050204u)
    }

    @Test
    fun compute_offsetAndLength_ignoresPrefixBytes() {
        val full = byteArrayOf(0xFF.toByte(), 0xEE.toByte(), 0xDD.toByte(), 0xCC.toByte(), 0x01, 0x02)
        val result = Fletcher32.compute(full, offset = 4, length = 2)
        assertThat(result).isEqualTo(0x02010201u)
    }

    @Test
    fun fletcher16_matchesKnownVectors() {
        assertThat(Fletcher16.compute(byteArrayOf(0x62))).isEqualTo(0x6262.toUShort())
        assertThat(Fletcher16.compute(byteArrayOf(0x01, 0x02))).isEqualTo(0x0403.toUShort())
    }
}
