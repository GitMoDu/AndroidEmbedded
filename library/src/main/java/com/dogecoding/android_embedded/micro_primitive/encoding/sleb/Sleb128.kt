package com.dogecoding.android_embedded.micro_primitive.encoding.sleb

/**
 * Signed Little Endian Base 128 (SLEB128) integer codec mirroring
 * `MicroPrimitive::Encoding::Sleb128::Codec<int64_t>`
 * (`MicroPrimitive/src/Encoding/Sleb/Codec.h`).
 *
 * Encoding produces shortest-form bytes; decoding accepts bounded non-minimal encodings
 * up to [MAX_ENCODED_SIZE] (10) bytes and rejects overflow or truncated sequences.
 */
object Sleb128 {

    const val MAX_ENCODED_SIZE: Int = 10

    enum class Status {
        OK,
        INVALID_ARGUMENT,
        OUTPUT_TOO_SMALL,
        TRUNCATED,
        OVERFLOW,
    }

    data class Result(
        val code: Status,
        val length: Int,
        val value: Long,
    ) {
        val isSuccess: Boolean
            get() = code == Status.OK
    }

    fun getEncodedSize(value: Long): Int {
        val negative = value < 0L
        var remaining: ULong = if (negative) (-(value + 1L)).toULong() else value.toULong()
        var length = 1
        while (remaining >= 64uL) {
            remaining = remaining shr 7
            length++
        }
        return length
    }

    fun encode(value: Long): ByteArray {
        val out = ByteArray(getEncodedSize(value))
        encode(value, out, 0, out.size)
        return out
    }

    fun encode(
        value: Long,
        output: ByteArray,
        offset: Int = 0,
        capacity: Int = output.size - offset,
    ): Result {
        if (offset < 0 || capacity < 0 || offset > output.size || capacity > output.size - offset) {
            return Result(Status.INVALID_ARGUMENT, 0, 0L)
        }
        val length = getEncodedSize(value)
        if (capacity < length) {
            return Result(Status.OUTPUT_TOO_SMALL, 0, 0L)
        }
        val negative = value < 0L
        var remaining: ULong = if (negative) (-(value + 1L)).toULong() else value.toULong()
        val xorMask = if (negative) 0x7F else 0
        for (i in 0 until length) {
            val part = ((remaining and 0x7FuL).toInt()) xor xorMask
            remaining = remaining shr 7
            output[offset + i] = (part or if (i + 1 < length) 0x80 else 0).toByte()
        }
        return Result(Status.OK, length, value)
    }

    fun decode(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
    ): Result {
        if (offset < 0 || length < 0 || offset > data.size || length > data.size - offset) {
            return Result(Status.INVALID_ARGUMENT, 0, 0L)
        }
        var value = 0uL
        for (i in 0 until MAX_ENCODED_SIZE) {
            if (i == length) {
                return Result(Status.TRUNCATED, 0, 0L)
            }
            val byte = data[offset + i].toInt() and 0xFF
            val part = byte and 0x7F
            val shift = i * 7
            val available = 64 - shift
            val mask = if (available < 7) 0x01 else 0x7F
            if (available < 7) {
                val sign = (part and 0x01) != 0
                val unused = 0x7E
                if ((part and unused) != (if (sign) unused else 0)) {
                    return Result(Status.OVERFLOW, 0, 0L)
                }
            }
            value = value or ((part and mask).toULong() shl shift)
            if ((byte and 0x80) == 0) {
                if ((part and 0x40) == 0) {
                    return Result(Status.OK, i + 1, value.toLong())
                }
                val valueMask = if (available < 7) {
                    ULong.MAX_VALUE
                } else {
                    (1uL shl (shift + 7)) - 1uL
                }
                val complement = (value.inv() and valueMask).toLong()
                return Result(Status.OK, i + 1, -1L - complement)
            }
        }
        return Result(Status.OVERFLOW, 0, 0L)
    }
}
