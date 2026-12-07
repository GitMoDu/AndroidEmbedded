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
