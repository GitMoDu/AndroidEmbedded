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
 * - `Error    { Boot { Code }?, Reset { Code }?, ... }`       (optional; extensible inside `Error`)
 * - `Log      { LogEntries = LogEntry[0..31] }`               (required; 0 entries allowed when `Error` is non-empty)
 * - `...`     optional consumer-defined extra structures at report root
 */
data class CfsErrorReport(
    val deviceId: UInt?,
    val firmwareVersion: FirmwareVersion?,
    val errorInfo: ErrorInfo?,
    val entries: List<LogEntry>,
    val document: CompactFieldStreamDocument,
) {
    /** Mirrors `Inertia::Components::CompactFieldStream::Documents::BootErrorEnum`. */
    enum class BootError(val code: UByte, val label: String) {
        NONE(0u, "None"),
        UNKNOWN(1u, "Unknown boot error"),
        OUT_OF_MEMORY(2u, "Out of memory"),
        STACK_OVERFLOW(3u, "Stack overflow"),
        ASSERTION_FAILED(4u, "Assertion failed"),
        HARD_FAULT(5u, "Hard fault"),
        FIRMWARE_INTEGRITY_FAILED(6u, "Firmware integrity failed"),
        INCOMPATIBLE_HARDWARE(7u, "Incompatible hardware"),
        INCOMPATIBLE_FIRMWARE(8u, "Incompatible firmware"),
        POWER_RAIL_FAULT(9u, "Power rail fault"),
        CLOCK_INIT_FAILED(10u, "Clock init failed"),
        CLOCK_FAULT(11u, "Clock fault"),
        STORAGE_INIT_FAILED(12u, "Storage init failed"),
        STORAGE_CORRUPT(13u, "Storage corrupt"),
        CONFIG_INVALID(14u, "Config invalid"),
        CALIBRATION_INVALID(15u, "Calibration invalid"),
        ODOMETRY_FAILED(16u, "Odometry failed"),
        BUS_INIT_FAILED(17u, "Bus init failed"),
        SENSOR_INIT_FAILED(18u, "Sensor init failed"),
        ACTUATOR_INIT_FAILED(19u, "Actuator init failed"),
        COMMS_INIT_FAILED(20u, "Comms init failed"),
        PERIPHERAL_INIT_FAILED(21u, "Peripheral init failed"),
        SELF_TEST_FAILED(22u, "Self-test failed"),
        THERMAL_FAULT(23u, "Thermal fault"),
        SAFETY_INTERLOCK_FAULT(24u, "Safety interlock fault"),
        BOOT_TIMEOUT(25u, "Boot timeout"),
        ;

        companion object {
            private val byCode = entries.associateBy { it.code }
            fun fromCode(code: UByte): BootError? = byCode[code]
        }
    }

    /** Mirrors `Inertia::Components::CompactFieldStream::Documents::ResetCauseEnum`. */
    enum class ResetCause(val code: UByte, val label: String) {
        UNKNOWN(0u, "Unknown"),
        POWER_ON(1u, "Power-on"),
        EXTERNAL_PIN(2u, "External pin"),
        BROWN_OUT(3u, "Brown-out"),
        POWER_GLITCH(4u, "Power glitch"),
        WATCHDOG(5u, "Watchdog"),
        WINDOW_WATCHDOG(6u, "Window watchdog"),
        TASK_WATCHDOG(7u, "Task watchdog"),
        INTERRUPT_WATCHDOG(8u, "Interrupt watchdog"),
        SOFTWARE(9u, "Software"),
        PANIC(10u, "Panic"),
        CPU_LOCKUP(11u, "CPU lockup"),
        STACK_OVERFLOW(12u, "Stack overflow"),
        MEMORY_FAULT(13u, "Memory fault"),
        CLOCK_FAILURE(14u, "Clock failure"),
        THERMAL_SHUTDOWN(15u, "Thermal shutdown"),
        LOW_POWER_WAKE(16u, "Low-power wake"),
        DEBUGGER(17u, "Debugger"),
        BOOTLOADER(18u, "Bootloader"),
        ;

        companion object {
            private val byCode = entries.associateBy { it.code }
            fun fromCode(code: UByte): ResetCause? = byCode[code]
        }
    }

    data class ErrorInfo(
        val bootCode: UByte? = null,
        val resetCode: UByte? = null,
    ) {
        val bootError: BootError?
            get() = bootCode?.let { BootError.fromCode(it) }

        val resetCause: ResetCause?
            get() = resetCode?.let { ResetCause.fromCode(it) }

        val bootLabel: String?
            get() = bootCode?.let { code ->
                BootError.fromCode(code)?.label ?: "Boot #${code.toInt()}"
            }

        val resetLabel: String?
            get() = resetCode?.let { code ->
                ResetCause.fromCode(code)?.label ?: "Reset #${code.toInt()}"
            }

        val isEmpty: Boolean
            get() = (bootCode == null || bootCode == 0u.toUByte()) &&
                (resetCode == null || resetCode == 0u.toUByte())

        companion object {
            fun of(
                boot: BootError = BootError.NONE,
                reset: ResetCause = ResetCause.UNKNOWN,
            ): ErrorInfo = ErrorInfo(
                bootCode = boot.code.takeIf { it != 0u.toUByte() },
                resetCode = reset.code.takeIf { it != 0u.toUByte() },
            )
        }
    }

    data class FirmwareVersion(
        val major: ULong = 0uL,
        val minor: ULong = 0uL,
        val patch: ULong = 0uL,
    ) {
        val isEmpty: Boolean get() = major == 0uL && minor == 0uL && patch == 0uL

        override fun toString(): String = "$major.$minor.$patch"
    }

    /** Consumer extension writer appended after the core ErrorReport structures. */
    fun interface Extension {
        fun write(encoder: CompactFieldStreamEncoder)
    }

    /** Child nodes inside `Error { ... }` outside the core `Boot` and `Reset` sub-structures. */
    val errorExtraChildren: List<CompactFieldStreamDocument.CfsNode>
        get() = document.findFirstStructure(CfsConcept.ERROR)?.children?.filterNot { node ->
            node is CompactFieldStreamDocument.CfsNode.Structure &&
                node.conceptId in CORE_ERROR_CONCEPT_IDS
        }.orEmpty()

    fun findErrorExtraStructure(concept: CfsConcept): CompactFieldStreamDocument.CfsNode.Structure? =
        findErrorExtraStructure(concept.id)

    fun findErrorExtraStructure(conceptId: ULong): CompactFieldStreamDocument.CfsNode.Structure? =
        errorExtraChildren
            .filterIsInstance<CompactFieldStreamDocument.CfsNode.Structure>()
            .firstOrNull { it.conceptId == conceptId }

    /** Top-level CFS nodes outside the core `Id`, `Device`, `Firmware`, `Error`, and `Log` sections. */
    val extraChildren: List<CompactFieldStreamDocument.CfsNode>
        get() = document.children.filterNot { node ->
            node is CompactFieldStreamDocument.CfsNode.Structure &&
                node.conceptId in CORE_CONCEPT_IDS
        }

    fun findExtraStructure(concept: CfsConcept): CompactFieldStreamDocument.CfsNode.Structure? =
        findExtraStructure(concept.id)

    fun findExtraStructure(conceptId: ULong): CompactFieldStreamDocument.CfsNode.Structure? =
        extraChildren
            .filterIsInstance<CompactFieldStreamDocument.CfsNode.Structure>()
            .firstOrNull { it.conceptId == conceptId }

    companion object {
        const val STREAM_VERSION: ULong = 1uL
        const val DOCUMENT_ID: ULong = 0x9284FC9CuL // CRC32("InertiaError")
        const val SCHEMA_VERSION: ULong = 1uL
        const val MAX_ENTRIES: Int = CompactFieldStreamEncoder.MAX_LOG_ENTRIES_PER_FIELD

        private val CORE_CONCEPT_IDS: Set<ULong> = setOf(
            CfsConcept.ID.id,
            CfsConcept.DEVICE.id,
            CfsConcept.FIRMWARE.id,
            CfsConcept.ERROR.id,
            CfsConcept.LOG.id,
        )

        private val CORE_ERROR_CONCEPT_IDS: Set<ULong> = setOf(
            CfsConcept.BOOT.id,
            CfsConcept.RESET.id,
        )

        fun fromDocument(document: CompactFieldStreamDocument): CfsErrorReport? {
            if (document.version != STREAM_VERSION) return null

            val idNode = document.findFirstStructure(CfsConcept.ID) ?: return null
            val docId = idNode.findFirstNumeric(CfsNumeric.CODE)?.asUnsigned() ?: return null
            val schemaVersion = idNode.findFirstNumeric(CfsNumeric.VERSION)?.asUnsigned() ?: return null
            if (docId != DOCUMENT_ID || schemaVersion != SCHEMA_VERSION) return null

            val logNodes = document.findStructures(CfsConcept.LOG)
            if (logNodes.isEmpty()) return null
            var hasLogEntriesField = false
            val entries = mutableListOf<LogEntry>()
            for (logNode in logNodes) {
                for (entriesNode in logNode.findAllLogEntries()) {
                    hasLogEntriesField = true
                    entries.addAll(entriesNode.entries)
                }
            }
            if (!hasLogEntriesField) return null

            val errorNode = document.findFirstStructure(CfsConcept.ERROR)
            val errorInfo = errorNode?.let { node ->
                val bootCode = node.findFirstStructure(CfsConcept.BOOT)
                    ?.findFirstNumeric(CfsNumeric.CODE)
                    ?.asUnsigned()
                    ?.let { raw ->
                        if (raw in 1uL..UByte.MAX_VALUE.toULong()) raw.toUByte() else null
                    }
                val resetCode = node.findFirstStructure(CfsConcept.RESET)
                    ?.findFirstNumeric(CfsNumeric.CODE)
                    ?.asUnsigned()
                    ?.let { raw ->
                        if (raw in 1uL..UByte.MAX_VALUE.toULong()) raw.toUByte() else null
                    }
                ErrorInfo(bootCode = bootCode, resetCode = resetCode).takeIf { !it.isEmpty }
            }

            val hasErrorExtras = errorNode?.children?.any { node ->
                !(node is CompactFieldStreamDocument.CfsNode.Structure &&
                    node.conceptId in CORE_ERROR_CONCEPT_IDS)
            } == true

            if (entries.isEmpty() && errorInfo == null && !hasErrorExtras) return null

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
                errorInfo = errorInfo,
                entries = entries.toList(),
                document = document,
            )
        }

        fun parse(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): CfsErrorReport? =
            when (val parsed = CompactFieldStreamDocument.parse(bytes, offset, length)) {
                is CompactFieldStreamDocument.ParseResult.Valid -> fromDocument(parsed.document)
                is CompactFieldStreamDocument.ParseResult.Invalid -> null
            }

        /**
         * Writes the core `ErrorReport` v1 structures (`Version`, `Id`, optional `Device`,
         * optional `Firmware`, optional `Error` including any [errorExtras], mandatory `Log`) into
         * [encoder] without calling [CompactFieldStreamEncoder.finish], allowing callers to append
         * report-level extra structures before finishing.
         */
        fun writeBase(
            encoder: CompactFieldStreamEncoder,
            entries: List<LogEntry> = emptyList(),
            deviceId: UInt = 0u,
            firmwareVersion: FirmwareVersion? = null,
            errorInfo: ErrorInfo? = null,
            errorExtras: List<Extension> = emptyList(),
        ) {
            require(entries.size <= MAX_ENTRIES) {
                "ErrorReport supports at most $MAX_ENTRIES entries per LogEntries field."
            }
            val hasErrorInfo = errorInfo != null && !errorInfo.isEmpty
            val hasErrorSection = hasErrorInfo || errorExtras.isNotEmpty()
            require(entries.isNotEmpty() || hasErrorSection) {
                "ErrorReport requires at least one LogEntry, a non-empty ErrorInfo, or errorExtras."
            }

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

            if (hasErrorSection) {
                check(encoder.beginStructure(CfsConcept.ERROR) == CfsResult.SUCCESS)
                val bootCode = errorInfo?.bootCode
                if (bootCode != null && bootCode != 0u.toUByte()) {
                    check(encoder.beginStructure(CfsConcept.BOOT) == CfsResult.SUCCESS)
                    check(encoder.writeUnsigned(CfsNumeric.CODE, bootCode.toULong()) == CfsResult.SUCCESS)
                    check(encoder.endStructure() == CfsResult.SUCCESS)
                }
                val resetCode = errorInfo?.resetCode
                if (resetCode != null && resetCode != 0u.toUByte()) {
                    check(encoder.beginStructure(CfsConcept.RESET) == CfsResult.SUCCESS)
                    check(encoder.writeUnsigned(CfsNumeric.CODE, resetCode.toULong()) == CfsResult.SUCCESS)
                    check(encoder.endStructure() == CfsResult.SUCCESS)
                }
                for (errorExtra in errorExtras) {
                    errorExtra.write(encoder)
                }
                check(encoder.endStructure() == CfsResult.SUCCESS)
            }

            check(encoder.beginStructure(CfsConcept.LOG) == CfsResult.SUCCESS)
            check(encoder.writeLogEntries(entries) == CfsResult.SUCCESS)
            check(encoder.endStructure() == CfsResult.SUCCESS)
        }

        fun encode(
            entries: List<LogEntry> = emptyList(),
            deviceId: UInt = 0u,
            firmwareVersion: FirmwareVersion? = null,
            errorInfo: ErrorInfo? = null,
            errorExtras: List<Extension> = emptyList(),
            vararg extras: Extension,
        ): ByteArray {
            val encoder = CompactFieldStreamEncoder()
            writeBase(encoder, entries, deviceId, firmwareVersion, errorInfo, errorExtras)
            for (extra in extras) {
                extra.write(encoder)
            }
            check(encoder.finish() == CfsResult.SUCCESS)
            return encoder.toByteArray()
        }
    }
}
