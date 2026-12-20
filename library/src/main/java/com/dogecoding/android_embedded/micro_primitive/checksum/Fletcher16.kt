package com.dogecoding.android_embedded.micro_primitive.checksum

/**
 * Bit-exact Kotlin mirror of `MicroPrimitive::Checksum::Fletcher::Calculator16`
 * (`MicroPrimitive/src/Checksum/Fletcher.h`).
 *
 * 8-bit accumulators modulo 255 (`0xFF`), packed as `(sum2 << 8) | sum1`.
 * Supports streaming updates, saved/restored state, and non-destructive digests.
 */
@OptIn(ExperimentalUnsignedTypes::class)
class Fletcher16 {

    data class SavedState(
        val sum1: UShort,
        val sum2: UShort,
    )

    private var sum1: UShort = 0u
    private var sum2: UShort = 0u

    fun getState(): SavedState = SavedState(sum1 = sum1, sum2 = sum2)

    fun setState(state: SavedState) {
        sum1 = (state.sum1.toInt() % MODULUS_INT).toUShort()
        sum2 = (state.sum2.toInt() % MODULUS_INT).toUShort()
    }

    fun reset(s1: UShort = 0u, s2: UShort = 0u) {
        sum1 = (s1.toInt() % MODULUS_INT).toUShort()
        sum2 = (s2.toInt() % MODULUS_INT).toUShort()
    }

    fun begin(s1: UShort = 0u, s2: UShort = 0u) = reset(s1, s2)

    fun add(value: UByte) {
        var s1 = sum1.toInt() + value.toInt()
        if (s1 >= MODULUS_INT) {
            s1 -= MODULUS_INT
        }
        var s2 = sum2.toInt() + s1
        if (s2 >= MODULUS_INT) {
            s2 -= MODULUS_INT
        }
        sum1 = s1.toUShort()
        sum2 = s2.toUShort()
    }

    fun add(value: Byte) {
        add(value.toUByte())
    }

    fun add(bytes: UByteArray, size: Int = bytes.size, offset: Int = 0) {
        require(offset >= 0 && size >= 0 && offset + size <= bytes.size) {
            "Invalid slice: offset=$offset, size=$size, capacity=${bytes.size}"
        }
        for (i in 0 until size) {
            add(bytes[i + offset])
        }
    }

    fun add(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) {
            "Invalid slice: offset=$offset, length=$length, size=${bytes.size}"
        }
        for (i in offset until (offset + length)) {
            add(bytes[i].toUByte())
        }
    }

    fun update(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) =
        add(bytes, offset, length)

    fun digest(): UShort = (sum1.toInt() or (sum2.toInt() shl 8)).toUShort()

    fun getFletcher(): UShort = digest()

    companion object {
        private const val MODULUS_INT: Int = 0xFF

        fun compute(
            data: ByteArray,
            offset: Int = 0,
            length: Int = data.size - offset,
            s1: UShort = 0u,
            s2: UShort = 0u,
        ): UShort {
            val fletcher = Fletcher16()
            fletcher.reset(s1, s2)
            fletcher.add(data, offset, length)
            return fletcher.digest()
        }

        fun compute(
            data: UByteArray,
            size: Int = data.size,
            offset: Int = 0,
            s1: UShort = 0u,
            s2: UShort = 0u,
        ): UShort {
            val fletcher = Fletcher16()
            fletcher.reset(s1, s2)
            fletcher.add(data, size, offset)
            return fletcher.digest()
        }
    }
}
