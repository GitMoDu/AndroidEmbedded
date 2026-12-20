package com.dogecoding.android_embedded.micro_primitive.encoding.uleb

/**
 * Unsigned Little Endian Base 128 (ULEB128) integer codec mirroring
 * `MicroPrimitive::Encoding::Uleb128::Codec<uint64_t>`
 * (`MicroPrimitive/src/Encoding/Uleb/Codec.h`).
 *
 * Encoding produces shortest-form bytes; decoding accepts bounded non-minimal encodings
 * up to [MAX_ENCODED_SIZE] (10) bytes and rejects overflow or truncated sequences.
 */
object Uleb128 {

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
        val value: ULong,
    ) {
        val isSuccess: Boolean
            get() = code == Status.OK
    }

    fun getEncodedSize(value: ULong): Int {
        var length = 1
        var remaining = value
        while (remaining >= 128uL) {
            remaining = remaining shr 7
            length++
        }
        return length
    }

    fun encode(value: ULong): ByteArray {
        val out = ByteArray(getEncodedSize(value))
        encode(value, out, 0, out.size)
        return out
    }

    fun encode(
        value: ULong,
        output: ByteArray,
        offset: Int = 0,
        capacity: Int = output.size - offset,
    ): Result {
        if (offset < 0 || capacity < 0 || offset > output.size || capacity > output.size - offset) {
            return Result(Status.INVALID_ARGUMENT, 0, 0uL)
        }
        val length = getEncodedSize(value)
        if (capacity < length) {
            return Result(Status.OUTPUT_TOO_SMALL, 0, 0uL)
        }
        var remaining = value
        for (i in 0 until length) {
            val part = (remaining and 0x7FuL).toInt()
            remaining = remaining shr 7
            output[offset + i] = (part or if (remaining != 0uL) 0x80 else 0).toByte()
        }
        return Result(Status.OK, length, value)
    }

    fun decode(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
    ): Result {
        if (offset < 0 || length < 0 || offset > data.size || length > data.size - offset) {
            return Result(Status.INVALID_ARGUMENT, 0, 0uL)
        }
        var value = 0uL
        for (i in 0 until MAX_ENCODED_SIZE) {
            if (i == length) {
                return Result(Status.TRUNCATED, 0, 0uL)
            }
            val byte = data[offset + i].toInt() and 0xFF
            val part = (byte and 0x7F).toULong()
            val shift = i * 7
            if (part > (ULong.MAX_VALUE shr shift)) {
                return Result(Status.OVERFLOW, 0, 0uL)
            }
            value = value or (part shl shift)
            if ((byte and 0x80) == 0) {
                return Result(Status.OK, i + 1, value)
            }
        }
        return Result(Status.OVERFLOW, 0, 0uL)
    }
}
