package com.dogecoding.android_embedded.inertia.components.compact_field_stream.documents

import com.dogecoding.android_embedded.inertia.components.compact_field_stream.CfsConcept
import com.dogecoding.android_embedded.inertia.components.compact_field_stream.CfsNumeric
import com.dogecoding.android_embedded.inertia.components.compact_field_stream.CfsResult
import com.dogecoding.android_embedded.inertia.components.compact_field_stream.CompactFieldStreamDocument
import com.dogecoding.android_embedded.inertia.components.compact_field_stream.CompactFieldStreamEncoder
import com.dogecoding.android_embedded.inertia.components.log.model.LogEntry

/**
 * Concrete CompactFieldStream (CFS) v1 Error Report document mirroring
 * `Inertia::Components::CompactFieldStream::Documents::ErrorReport`.
 *
 * Schema v1 (`Id.Code = 0x9284FC9C`, `CRC32("InertiaError")`):
 * - `Id       { Code, Version = 1 }`                          (required)
 * - `Device   { Code }`                                       (optional, omitted if 0)
 * - `Firmware { VersionMajor, VersionMinor, VersionPatch }`   (optional, omitted if 0.0.0)
 * - `Log      { LogEntries = LogEntry[1..31] }`               (required)
 */
data class CfsErrorReport(
    val deviceId: UInt?,
    val firmwareVersion: FirmwareVersion?,
    val entries: List<LogEntry>,
    val document: CompactFieldStreamDocument,
) {
    data class FirmwareVersion(
        val major: ULong = 0uL,
        val minor: ULong = 0uL,
        val patch: ULong = 0uL,
    ) {
        val isEmpty: Boolean get() = major == 0uL && minor == 0uL && patch == 0uL

        override fun toString(): String = "$major.$minor.$patch"
    }

    companion object {
        const val STREAM_VERSION: ULong = 1uL
        const val DOCUMENT_ID: ULong = 0x9284FC9CuL // CRC32("InertiaError")
        const val SCHEMA_VERSION: ULong = 1uL
        const val MAX_ENTRIES: Int = CompactFieldStreamEncoder.MAX_LOG_ENTRIES_PER_FIELD

        fun fromDocument(document: CompactFieldStreamDocument): CfsErrorReport? {
            if (document.version != STREAM_VERSION) return null

            val idNode = document.findFirstStructure(CfsConcept.ID) ?: return null
            val docId = idNode.findFirstNumeric(CfsNumeric.CODE)?.asUnsigned() ?: return null
            val schemaVersion = idNode.findFirstNumeric(CfsNumeric.VERSION)?.asUnsigned() ?: return null
            if (docId != DOCUMENT_ID || schemaVersion != SCHEMA_VERSION) return null

            val logNodes = document.findStructures(CfsConcept.LOG)
            if (logNodes.isEmpty()) return null
            val entries = mutableListOf<LogEntry>()
            for (logNode in logNodes) {
                for (entriesNode in logNode.findAllLogEntries()) {
                    entries.addAll(entriesNode.entries)
                }
            }
            if (entries.isEmpty()) return null

            val deviceNode = document.findFirstStructure(CfsConcept.DEVICE)
            val deviceId = deviceNode?.findFirstNumeric(CfsNumeric.CODE)?.asUnsigned()?.let { raw ->
                if (raw <= UInt.MAX_VALUE.toULong() && raw != 0uL) raw.toUInt() else null
            }

            val firmwareNode = document.findFirstStructure(CfsConcept.FIRMWARE)
            val firmwareVersion = firmwareNode?.let { node ->
                val major = node.findFirstNumeric(CfsNumeric.VERSION_MAJOR)?.asUnsigned() ?: 0uL
                val minor = node.findFirstNumeric(CfsNumeric.VERSION_MINOR)?.asUnsigned() ?: 0uL
                val patch = node.findFirstNumeric(CfsNumeric.VERSION_PATCH)?.asUnsigned() ?: 0uL
                FirmwareVersion(major, minor, patch).takeIf { !it.isEmpty }
            }

            return CfsErrorReport(
                deviceId = deviceId,
                firmwareVersion = firmwareVersion,
                entries = entries.toList(),
                document = document,
            )
        }

        fun parse(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): CfsErrorReport? =
            when (val parsed = CompactFieldStreamDocument.parse(bytes, offset, length)) {
                is CompactFieldStreamDocument.ParseResult.Valid -> fromDocument(parsed.document)
                is CompactFieldStreamDocument.ParseResult.Invalid -> null
            }

        fun encode(
            entries: List<LogEntry>,
            deviceId: UInt = 0u,
            firmwareVersion: FirmwareVersion? = null,
        ): ByteArray {
            require(entries.isNotEmpty()) { "ErrorReport requires at least one LogEntry." }
            require(entries.size <= MAX_ENTRIES) {
                "ErrorReport supports at most $MAX_ENTRIES entries per LogEntries field."
            }

            val encoder = CompactFieldStreamEncoder()
            check(encoder.writeVersion(STREAM_VERSION) == CfsResult.SUCCESS)

            check(encoder.beginStructure(CfsConcept.ID) == CfsResult.SUCCESS)
            check(encoder.writeUnsigned(CfsNumeric.CODE, DOCUMENT_ID) == CfsResult.SUCCESS)
            check(encoder.writeUnsigned(CfsNumeric.VERSION, SCHEMA_VERSION) == CfsResult.SUCCESS)
            check(encoder.endStructure() == CfsResult.SUCCESS)

            if (deviceId != 0u) {
                check(encoder.beginStructure(CfsConcept.DEVICE) == CfsResult.SUCCESS)
                check(encoder.writeUnsigned(CfsNumeric.CODE, deviceId.toULong()) == CfsResult.SUCCESS)
                check(encoder.endStructure() == CfsResult.SUCCESS)
            }

            if (firmwareVersion != null && !firmwareVersion.isEmpty) {
                check(encoder.beginStructure(CfsConcept.FIRMWARE) == CfsResult.SUCCESS)
                check(encoder.writeUnsigned(CfsNumeric.VERSION_MAJOR, firmwareVersion.major) == CfsResult.SUCCESS)
                check(encoder.writeUnsigned(CfsNumeric.VERSION_MINOR, firmwareVersion.minor) == CfsResult.SUCCESS)
                check(encoder.writeUnsigned(CfsNumeric.VERSION_PATCH, firmwareVersion.patch) == CfsResult.SUCCESS)
                check(encoder.endStructure() == CfsResult.SUCCESS)
            }

            check(encoder.beginStructure(CfsConcept.LOG) == CfsResult.SUCCESS)
            check(encoder.writeLogEntries(entries) == CfsResult.SUCCESS)
            check(encoder.endStructure() == CfsResult.SUCCESS)

            check(encoder.finish() == CfsResult.SUCCESS)
            return encoder.toByteArray()
        }
    }
}
