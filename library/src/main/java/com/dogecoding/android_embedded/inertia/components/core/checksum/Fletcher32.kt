package com.dogecoding.android_embedded.inertia.components.core.checksum

/**
 * Bit-exact Kotlin mirror of `Inertia::Components::Core::Checksum::Fletcher32`
 * (`src/Components/Core/Checksum/Fletcher.h`).
 *
 * Processes 16-bit little-endian words over a byte slice (zero-padding the high byte
 * if the slice length is odd), matching `Fletcher32::ComputeBytes` and
 * `VersionedRecord::Codec::ComputeChecksum`.
 */
class Fletcher32 {

    private var s1: Long = 0L
    private var s2: Long = 0L

    fun begin(initialS1: UShort = 0u, initialS2: UShort = 0u) {
        s1 = initialS1.toLong() % MODULO
        s2 = initialS2.toLong() % MODULO
    }

    fun addWord(word: Int) {
        s1 += (word and 0xFFFF).toLong()
        if (s1 >= MODULO) s1 -= MODULO
        s2 += s1
        if (s2 >= MODULO) s2 -= MODULO
    }

    fun addBytes(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
    ) {
        require(offset >= 0 && length >= 0 && offset + length <= data.size) {
            "Invalid slice: offset=$offset, length=$length, size=${data.size}"
        }
        var index = 0
        while (index < length) {
            val lo = data[offset + index].toInt() and 0xFF
            val hi = if (index + 1 < length) {
                data[offset + index + 1].toInt() and 0xFF
            } else {
                0
            }
            addWord(lo or (hi shl 8))
            index += 2
        }
    }

    fun getFletcher(): UInt {
        var r1 = s1
        var r2 = s2
        if (r1 >= MODULO) r1 -= MODULO
        if (r2 >= MODULO) r2 -= MODULO
        return (((r2 and 0xFFFFL) shl 16) or (r1 and 0xFFFFL)).toUInt()
    }

    companion object {
        private const val MODULO: Long = 0xFFFFL // 65535

        fun compute(
            data: ByteArray,
            offset: Int = 0,
            length: Int = data.size - offset,
            s1: UShort = 0u,
            s2: UShort = 0u,
        ): UInt {
            val fletcher = Fletcher32()
            fletcher.begin(s1, s2)
            fletcher.addBytes(data, offset, length)
            return fletcher.getFletcher()
        }
    }
}
