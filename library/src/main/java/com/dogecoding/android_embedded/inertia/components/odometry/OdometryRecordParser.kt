package com.dogecoding.android_embedded.inertia.components.odometry

import com.dogecoding.android_embedded.inertia.components.date_time.TextDate
import com.dogecoding.android_embedded.inertia.components.storage.versioned_record.VersionedRecordCodec
import com.dogecoding.android_embedded.inertia.components.storage.versioned_record.VersionedRecordHeader
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Parses an `Inertia::Components::Odometry::OdometryStorageStruct<InstallationOdometryType>`
 * from little-endian bytes and verifies the `Inertia::Components::Storage::VersionedRecord`
 * Fletcher-32 checksum.
 *
 * Note: AVR targets (`ATmega328P`, `ATtiny85`) have 1-byte struct alignment, so `TextDateStruct`
 * (4 bytes) is immediately followed by `BootCounter` (8 bytes) and `UpTimeSeconds` (8 bytes) with
 * zero padding.
 */
object OdometryRecordParser {

    sealed interface ParseResult {
        data class Valid(
            val header: VersionedRecordHeader,
            val base: OdometryBase,
            val installationPayload: ByteArray,
        ) : ParseResult

        data class Invalid(
            val reason: String,
            val header: VersionedRecordHeader? = null,
        ) : ParseResult
    }

    fun parse(bytes: ByteArray): ParseResult {
        val minSize = VersionedRecordHeader.BYTE_SIZE + OdometryBase.PACKED_BYTE_SIZE
        if (bytes.size < minSize) {
            return ParseResult.Invalid(
                reason = "Record too short: expected at least $minSize bytes, got ${bytes.size}",
            )
        }

        return when (val recordResult = VersionedRecordCodec.parse(bytes)) {
            is VersionedRecordCodec.ParseResult.Invalid -> {
                ParseResult.Invalid(
                    reason = recordResult.reason,
                    header = recordResult.header,
                )
            }

            is VersionedRecordCodec.ParseResult.Valid -> {
                val payload = recordResult.payload
                if (payload.size < OdometryBase.PACKED_BYTE_SIZE) {
                    return ParseResult.Invalid(
                        reason = "Odometry payload too short: expected at least ${OdometryBase.PACKED_BYTE_SIZE} bytes, got ${payload.size}",
                        header = recordResult.header,
                    )
                }

                val buffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
                val year = buffer.short.toInt() and 0xFFFF
                val month = buffer.get().toInt() and 0xFF
                val day = buffer.get().toInt() and 0xFF
                val bootCounter = buffer.long.toULong()
                val upTimeSeconds = buffer.long.toULong()

                val remaining = ByteArray(buffer.remaining())
                buffer.get(remaining)

                ParseResult.Valid(
                    header = recordResult.header,
                    base = OdometryBase(
                        startDate = TextDate(year = year, month = month, day = day),
                        bootCounter = bootCounter,
                        upTimeSeconds = upTimeSeconds,
                    ),
                    installationPayload = remaining,
                )
            }
        }
    }
}

/**
 * Portable little-endian encoder mirroring `Inertia::Components::Odometry::WireCodec`.
 *
 * Encodes `[VersionedRecordHeader: 8 B][OdometryBase: 20 B][installationPayload: N B]`
 * with Fletcher-32 checksum over bytes `[4 .. totalSize)`.
 */
object OdometryRecordCodec {
    fun encode(
        base: OdometryBase,
        installationPayload: ByteArray = ByteArray(0),
        version: Int = 1,
    ): ByteArray {
        val dataSize = OdometryBase.PACKED_BYTE_SIZE + installationPayload.size
        val totalSize = VersionedRecordHeader.BYTE_SIZE + dataSize
        val buffer = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(0) // placeholder Fletcher-32 checksum
        buffer.putShort((version and 0xFFFF).toShort())
        buffer.putShort((dataSize and 0xFFFF).toShort())
        buffer.putShort((base.startDate.year and 0xFFFF).toShort())
        buffer.put((base.startDate.month and 0xFF).toByte())
        buffer.put((base.startDate.day and 0xFF).toByte())
        buffer.putLong(base.bootCounter.toLong())
        buffer.putLong(base.upTimeSeconds.toLong())
        buffer.put(installationPayload)

        val bytes = buffer.array()
        val checksum = com.dogecoding.android_embedded.inertia.components.core.checksum.Fletcher32
            .compute(bytes, offset = 4, length = bytes.size - 4)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(0, checksum.toInt())
        return bytes
    }
}

