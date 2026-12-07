package com.dogecoding.android_embedded.inertia.components.storage.versioned_record

import com.dogecoding.android_embedded.inertia.components.core.checksum.Fletcher32
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Wire-format codec for `Inertia::Components::Storage::VersionedRecord`
 * (`src/Components/Storage/VersionedRecord/WireCodec.h`).
 *
 * Layout (little-endian):
 * ```
 * +0  uint32_t Checksum  (Fletcher-32 over bytes [4 .. 8 + Size))
 * +4  uint16_t Version
 * +6  uint16_t Size      (byte length of Payload)
 * +8  uint8_t  Payload[Size]
 * ```
 */
object VersionedRecordCodec {

    sealed interface ParseResult {
        data class Valid(
            val header: VersionedRecordHeader,
            val payload: ByteArray,
        ) : ParseResult {
            override fun equals(other: Any?): Boolean =
                this === other || (other is Valid && header == other.header && payload.contentEquals(other.payload))

            override fun hashCode(): Int = 31 * header.hashCode() + payload.contentHashCode()
        }

        data class Invalid(
            val reason: String,
            val header: VersionedRecordHeader? = null,
        ) : ParseResult
    }

    fun parse(bytes: ByteArray): ParseResult {
        if (bytes.size < VersionedRecordHeader.BYTE_SIZE) {
            return ParseResult.Invalid(
                reason = "Record too short: expected at least ${VersionedRecordHeader.BYTE_SIZE} bytes, got ${bytes.size}",
            )
        }

        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val storedChecksum = buffer.int.toUInt()
        val version = buffer.short.toInt() and 0xFFFF
        val dataSize = buffer.short.toInt() and 0xFFFF
        val header = VersionedRecordHeader(
            checksum = storedChecksum,
            version = version,
            payloadSize = dataSize,
        )

        val expectedTotalSize = VersionedRecordHeader.BYTE_SIZE + dataSize
        if (bytes.size != expectedTotalSize) {
            return ParseResult.Invalid(
                reason = "Size mismatch: header declares $dataSize data bytes ($expectedTotalSize total), got ${bytes.size}",
                header = header,
            )
        }

        val computedChecksum = Fletcher32.compute(
            data = bytes,
            offset = 4, // Checksum covers everything after uint32_t Checksum
            length = bytes.size - 4,
        )
        if (computedChecksum != storedChecksum) {
            return ParseResult.Invalid(
                reason = "Fletcher32 mismatch: expected 0x${storedChecksum.toString(16)}, computed 0x${computedChecksum.toString(16)}",
                header = header,
            )
        }

        val payload = ByteArray(dataSize)
        if (dataSize > 0) {
            buffer.get(payload)
        }

        return ParseResult.Valid(header = header, payload = payload)
    }

    fun encode(version: Int, payload: ByteArray): ByteArray {
        val totalSize = VersionedRecordHeader.BYTE_SIZE + payload.size
        val out = ByteArray(totalSize)
        val buffer = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(0) // placeholder for Checksum
        buffer.putShort((version and 0xFFFF).toShort())
        buffer.putShort((payload.size and 0xFFFF).toShort())
        if (payload.isNotEmpty()) {
            buffer.put(payload)
        }
        val checksum = Fletcher32.compute(out, offset = 4, length = totalSize - 4)
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).putInt(0, checksum.toInt())
        return out
    }
}
