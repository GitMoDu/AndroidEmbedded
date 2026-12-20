package com.dogecoding.android_embedded.micro_primitive.checksum

/**
 * Bit-exact Kotlin mirror of `MicroPrimitive::Checksum::Fletcher::Calculator32`
 * (`MicroPrimitive/src/Checksum/Fletcher.h`).
 *
 * 16-bit accumulators modulo 65535 (`0xFFFF`) over little-endian 16-bit words, packed as
 * `(sum2 << 16) | sum1`. Retains an odd trailing byte across incremental [addBytes]/[update]
 * calls and zero-pads only in the non-destructive [digest]/[getFletcher] snapshot.
 */
class Fletcher32 {

    data class SavedState(
        val sum1: UShort,
        val sum2: UShort,
        val pendingByte: UByte,
        val hasPending: Boolean,
    )

    private var s1: Long = 0L
    private var s2: Long = 0L
    private var pendingByte: Int = 0
    private var hasPending: Boolean = false

    fun getState(): SavedState = SavedState(
        sum1 = s1.toUShort(),
        sum2 = s2.toUShort(),
        pendingByte = pendingByte.toUByte(),
        hasPending = hasPending,
    )

    fun setState(state: SavedState) {
        s1 = state.sum1.toLong() % MODULO
        s2 = state.sum2.toLong() % MODULO
        pendingByte = state.pendingByte.toInt() and 0xFF
        hasPending = state.hasPending
    }

    fun reset(initialS1: UShort = 0u, initialS2: UShort = 0u) {
        s1 = initialS1.toLong() % MODULO
        s2 = initialS2.toLong() % MODULO
        pendingByte = 0
        hasPending = false
    }

    fun begin(initialS1: UShort = 0u, initialS2: UShort = 0u) = reset(initialS1, initialS2)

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
        var index = offset
        var remaining = length

        if (hasPending && remaining > 0) {
            val hi = data[index++].toInt() and 0xFF
            addWord(pendingByte or (hi shl 8))
            hasPending = false
            remaining--
        }

        while (remaining >= 2) {
            val lo = data[index].toInt() and 0xFF
            val hi = data[index + 1].toInt() and 0xFF
            addWord(lo or (hi shl 8))
            index += 2
            remaining -= 2
        }

        if (remaining > 0) {
            pendingByte = data[index].toInt() and 0xFF
            hasPending = true
        }
    }

    fun update(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
    ) = addBytes(data, offset, length)

    fun digest(): UInt {
        var r1 = s1
        var r2 = s2
        if (hasPending) {
            r1 += pendingByte.toLong()
            if (r1 >= MODULO) r1 -= MODULO
            r2 += r1
            if (r2 >= MODULO) r2 -= MODULO
        }
        if (r1 >= MODULO) r1 -= MODULO
        if (r2 >= MODULO) r2 -= MODULO
        return (((r2 and 0xFFFFL) shl 16) or (r1 and 0xFFFFL)).toUInt()
    }

    fun getFletcher(): UInt = digest()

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
            fletcher.reset(s1, s2)
            fletcher.addBytes(data, offset, length)
            return fletcher.digest()
        }
    }
}
