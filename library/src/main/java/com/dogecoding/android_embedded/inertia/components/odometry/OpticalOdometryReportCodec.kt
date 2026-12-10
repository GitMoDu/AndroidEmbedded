package com.dogecoding.android_embedded.inertia.components.odometry

import com.dogecoding.android_embedded.inertia.components.optical_output.protocol.OpticalOutputProtocol
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * Generic Inertia Layer 2 self-identifying optical odometry report payload format transmitted
 * over Layer 1 [OpticalOutputProtocol] (v1).
 *
 * Mirrors `Inertia::Components::Odometry::OpticalReport` (`Components/Odometry/OpticalReport.h`):
 * ```
 * [Version=2 (1 B)] [MessageKind=1 (1 B)] [InstallationId (4 B LE)]
 * [RecordFormat (2 B LE)] [ErrorCode (2 B LE)] [NameLen (1 B)] [LogLen (1 B)] [RecordLen (2 B LE)]
 * [Name UTF-8] [Log UTF-8] [Record bytes]
 * ```
 */
object OpticalOdometryReportProtocol {
    const val REPORT_VERSION: Int = 2
    const val ODOMETRY_MESSAGE: Int = 1
    const val BODY_HEADER_SIZE: Int = 14
    const val MAX_NAME_BYTES: Int = 64
    const val MAX_LOG_BYTES: Int = 128
}

data class OpticalOdometryReportMetadata(
    val protocolVersion: Int,
    val messageKind: Int,
    val installationId: Long,
    val installationName: String,
    val recordFormat: Int,
    val errorCode: Int,
    val errorLog: String,
) {
    val installationIdHex: String
        get() = String.format(Locale.US, "0x%08X", installationId and 0xFFFFFFFFL)

    val hasError: Boolean
        get() = errorCode != 0 || errorLog.isNotEmpty()
}

object OpticalOdometryReportParser {
    sealed interface ParseResult {
        data class Valid(
            val metadata: OpticalOdometryReportMetadata,
            val recordBytes: ByteArray,
        ) : ParseResult {
            override fun equals(other: Any?): Boolean =
                this === other || (
                    other is Valid &&
                        metadata == other.metadata &&
                        recordBytes.contentEquals(other.recordBytes)
                    )

            override fun hashCode(): Int =
                31 * metadata.hashCode() + recordBytes.contentHashCode()
        }

        data class Invalid(val reason: String) : ParseResult
    }

    fun parse(payloadBytes: ByteArray): ParseResult {
        if (payloadBytes.size < OpticalOdometryReportProtocol.BODY_HEADER_SIZE) {
            return ParseResult.Invalid(
                "Odometry report too short: ${payloadBytes.size} B (need >= ${OpticalOdometryReportProtocol.BODY_HEADER_SIZE} B)",
            )
        }

        val buf = ByteBuffer.wrap(payloadBytes).order(ByteOrder.LITTLE_ENDIAN)
        val version = buf.get().toInt() and 0xFF
        val messageKind = buf.get().toInt() and 0xFF
        val installationId = buf.int.toLong() and 0xFFFFFFFFL
        val recordFormat = buf.short.toInt() and 0xFFFF
        val errorCode = buf.short.toInt() and 0xFFFF
        val nameLen = buf.get().toInt() and 0xFF
        val logLen = buf.get().toInt() and 0xFF
        val recordLen = buf.short.toInt() and 0xFFFF

        if (version != OpticalOdometryReportProtocol.REPORT_VERSION) {
            return ParseResult.Invalid(
                "Unsupported odometry report version $version (expected ${OpticalOdometryReportProtocol.REPORT_VERSION})",
            )
        }
        if (messageKind != OpticalOdometryReportProtocol.ODOMETRY_MESSAGE) {
            return ParseResult.Invalid("Unsupported odometry report kind $messageKind")
        }
        if (nameLen > OpticalOdometryReportProtocol.MAX_NAME_BYTES) {
            return ParseResult.Invalid(
                "Installation name length $nameLen exceeds max ${OpticalOdometryReportProtocol.MAX_NAME_BYTES}",
            )
        }
        if (logLen > OpticalOdometryReportProtocol.MAX_LOG_BYTES) {
            return ParseResult.Invalid(
                "Error log length $logLen exceeds max ${OpticalOdometryReportProtocol.MAX_LOG_BYTES}",
            )
        }

        val expectedSize = OpticalOdometryReportProtocol.BODY_HEADER_SIZE + nameLen + logLen + recordLen
        if (payloadBytes.size != expectedSize) {
            return ParseResult.Invalid(
                "Odometry report size mismatch: got ${payloadBytes.size} B, expected $expectedSize B",
            )
        }

        val nameStart = OpticalOdometryReportProtocol.BODY_HEADER_SIZE
        val logStart = nameStart + nameLen
        val recordStart = logStart + logLen

        val installationName = decodeStrictUtf8(payloadBytes, nameStart, nameLen)
            ?: return ParseResult.Invalid("Installation name contains invalid UTF-8")
        val errorLog = decodeStrictUtf8(payloadBytes, logStart, logLen)
            ?: return ParseResult.Invalid("Error log contains invalid UTF-8")
        val recordBytes = payloadBytes.copyOfRange(recordStart, recordStart + recordLen)

        return ParseResult.Valid(
            metadata = OpticalOdometryReportMetadata(
                protocolVersion = version,
                messageKind = messageKind,
                installationId = installationId,
                installationName = installationName,
                recordFormat = recordFormat,
                errorCode = errorCode,
                errorLog = errorLog,
            ),
            recordBytes = recordBytes,
        )
    }

    private fun decodeStrictUtf8(bytes: ByteArray, offset: Int, length: Int): String? {
        if (length == 0) return ""
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }
}

object OpticalOdometryReportBuilder {
    fun buildPayload(
        installationId: Long,
        installationName: String = "",
        recordFormat: Int = 0,
        errorCode: Int = 0,
        errorLog: String = "",
        recordBytes: ByteArray = ByteArray(0),
    ): ByteArray {
        val nameBytes = installationName.toByteArray(Charsets.UTF_8)
        val logBytes = errorLog.toByteArray(Charsets.UTF_8)
        require(nameBytes.size <= OpticalOdometryReportProtocol.MAX_NAME_BYTES) {
            "installationName exceeds ${OpticalOdometryReportProtocol.MAX_NAME_BYTES} UTF-8 bytes"
        }
        require(logBytes.size <= OpticalOdometryReportProtocol.MAX_LOG_BYTES) {
            "errorLog exceeds ${OpticalOdometryReportProtocol.MAX_LOG_BYTES} UTF-8 bytes"
        }

        val totalSize = OpticalOdometryReportProtocol.BODY_HEADER_SIZE +
            nameBytes.size + logBytes.size + recordBytes.size
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(OpticalOdometryReportProtocol.REPORT_VERSION.toByte())
        buf.put(OpticalOdometryReportProtocol.ODOMETRY_MESSAGE.toByte())
        buf.putInt((installationId and 0xFFFFFFFFL).toInt())
        buf.putShort((recordFormat and 0xFFFF).toShort())
        buf.putShort((errorCode and 0xFFFF).toShort())
        buf.put(nameBytes.size.toByte())
        buf.put(logBytes.size.toByte())
        buf.putShort(recordBytes.size.toShort())
        buf.put(nameBytes)
        buf.put(logBytes)
        buf.put(recordBytes)
        return buf.array()
    }

    fun buildOpticalFrameBytes(
        installationId: Long,
        installationName: String = "",
        recordFormat: Int = 0,
        errorCode: Int = 0,
        errorLog: String = "",
        recordBytes: ByteArray = ByteArray(0),
    ): ByteArray = OpticalOutputProtocol.encodeFrameBytes(
        buildPayload(
            installationId = installationId,
            installationName = installationName,
            recordFormat = recordFormat,
            errorCode = errorCode,
            errorLog = errorLog,
            recordBytes = recordBytes,
        ),
    )
}
