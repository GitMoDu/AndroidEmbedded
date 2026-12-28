package com.dogecoding.android_embedded.inertia.components.compact_field_stream

import com.dogecoding.android_embedded.inertia.components.clock.log.ClockLogFormatter
import com.dogecoding.android_embedded.inertia.components.clock.log.Model as ClockLogModel
import com.dogecoding.android_embedded.inertia.components.compact_field_stream.documents.CfsErrorReport
import com.dogecoding.android_embedded.inertia.components.log.model.LogEntry
import com.dogecoding.android_embedded.inertia.components.log.model.LogType
import com.dogecoding.android_embedded.inertia.components.odometry.log.Model as OdometryLogModel
import com.dogecoding.android_embedded.inertia.components.odometry.log.OdometryLogFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.CRC32

class CfsErrorReportAndLogEntriesTest {

    @Test
    fun documentIdMatchesCrc32OfInertiaError() {
        val crc = CRC32().apply { update("InertiaError".toByteArray(Charsets.US_ASCII)) }.value
        assertEquals(CfsErrorReport.DOCUMENT_ID, crc.toULong())
    }

    @Test
    fun logEntriesFieldRoundTripsThroughCodecAndDocument() {
        val e0 = LogEntry(
            tag = OdometryLogModel.LOG_TAG.toUInt(),
            instance = 0u,
            type = LogType.Error,
            code = OdometryLogModel.OdometryErrorEnum.LoadFailed.code.toUByte(),
            value = 0x12u,
        )
        val e1 = LogEntry(
            tag = ClockLogModel.LOG_TAG.toUInt(),
            instance = 2u,
            type = LogType.Warning,
            code = ClockLogModel.ClockResultEnum.ReadFailed.code.toUByte(),
            value = 0xABu,
        )

        val encoder = CompactFieldStreamEncoder()
        assertEquals(CfsResult.SUCCESS, encoder.writeVersion(1uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeLogEntries(listOf(e0, e1)))
        assertEquals(CfsResult.SUCCESS, encoder.finish())

        val wire = encoder.toByteArray()
        // 1 (version) + 1 (code=10) + 1 (len=16) + 16 (2*8 LE bytes) = 19 bytes.
        assertEquals(19, wire.size)
        assertEquals(1, wire[0].toInt() and 0xFF)
        assertEquals(CfsNumeric.LOG_ENTRIES.code, wire[1].toInt() and 0xFF)
        assertEquals(16, wire[2].toInt() and 0xFF)

        // Verify exact little-endian tag bytes matching Inertia C++.
        val tag0 = OdometryLogModel.LOG_TAG
        assertEquals((tag0 and 0xFF).toInt(), wire[3].toInt() and 0xFF)
        assertEquals(((tag0 ushr 8) and 0xFF).toInt(), wire[4].toInt() and 0xFF)
        assertEquals(((tag0 ushr 16) and 0xFF).toInt(), wire[5].toInt() and 0xFF)
        assertEquals(((tag0 ushr 24) and 0xFF).toInt(), wire[6].toInt() and 0xFF)

        // Low-level decoder check.
        val decoder = CompactFieldStreamDecoder(wire)
        assertTrue(decoder.readVersion().isSuccess)
        val next = decoder.next()
        assertTrue(next.isSuccess)
        val decodedEntries = CompactFieldStreamDecoder.readLogEntries(next.entry!!)
        assertTrue(decodedEntries.isSuccess)
        assertEquals(listOf(e0, e1), decodedEntries.entries)

        // Document-level parse check.
        val parsed = CompactFieldStreamDocument.parse(wire)
        assertTrue(parsed is CompactFieldStreamDocument.ParseResult.Valid)
        val doc = (parsed as CompactFieldStreamDocument.ParseResult.Valid).document
        assertTrue(doc.hasLogEntries())
        assertEquals(listOf(e0, e1), doc.collectLogEntries())
    }

    @Test
    fun malformedLogEntriesLengthFallsBackToRawBytesWithoutBreakingFraming() {
        val encoder = CompactFieldStreamEncoder()
        assertEquals(CfsResult.SUCCESS, encoder.writeVersion(1uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeBytes(CfsNumeric.LOG_ENTRIES, byteArrayOf(1, 2, 3)))
        assertEquals(CfsResult.SUCCESS, encoder.finish())

        val wire = encoder.toByteArray()
        val parsed = CompactFieldStreamDocument.parse(wire)
        assertTrue(parsed is CompactFieldStreamDocument.ParseResult.Valid)
        val doc = (parsed as CompactFieldStreamDocument.ParseResult.Valid).document
        assertFalse(doc.hasLogEntries())
        assertTrue(doc.children.single() is CompactFieldStreamDocument.CfsNode.Bytes)

        val decoder = CompactFieldStreamDecoder(wire)
        assertTrue(decoder.readVersion().isSuccess)
        val entry = decoder.next().entry!!
        assertEquals(CfsResult.VALUE_OUT_OF_RANGE, CompactFieldStreamDecoder.readLogEntries(entry).result)
    }

    @Test
    fun errorReportMinimalMatchesExact25ByteWireSize() {
        val fault = LogEntry(
            tag = OdometryLogModel.LOG_TAG.toUInt(),
            instance = 0u,
            type = LogType.Error,
            code = OdometryLogModel.OdometryErrorEnum.LoadFailed.code.toUByte(),
            value = 7u,
        )

        val wire = CfsErrorReport.encode(listOf(fault))
        // 1 (ver) + 11 (Id) + 13 (Log { LogEntries[1] }) = 25 bytes exact (matches C++ test).
        assertEquals(25, wire.size)

        val report = CfsErrorReport.parse(wire)
        assertNotNull(report)
        assertNull(report!!.deviceId)
        assertNull(report.firmwareVersion)
        assertEquals(listOf(fault), report.entries)
    }

    @Test
    fun errorReportWithDeviceFirmwareAndMultipleEntriesMatchesExact55ByteWireSize() {
        val entries = listOf(
            LogEntry(1033721212u, 0u, LogType.Error, 3u, 0x50u),
            LogEntry(2691980192u, 0u, LogType.Error, 2u, 1u),
            LogEntry(
                OdometryLogModel.LOG_TAG.toUInt(),
                0u,
                LogType.Error,
                OdometryLogModel.OdometryErrorEnum.LoadFailed.code.toUByte(),
                0u,
            ),
        )

        val firmware = CfsErrorReport.FirmwareVersion(1uL, 2uL, 3uL)
        val errorInfo = CfsErrorReport.ErrorInfo.of(
            boot = CfsErrorReport.BootError.ODOMETRY_FAILED,
            reset = CfsErrorReport.ResetCause.BROWN_OUT,
        )
        val wire = CfsErrorReport.encode(
            entries = entries,
            deviceId = 42u,
            firmwareVersion = firmware,
            errorInfo = errorInfo,
        )
        // Matches C++ ErrorReportWithDeviceAndFirmware test: 68 bytes exact.
        assertEquals(68, wire.size)

        val report = CfsErrorReport.parse(wire)
        assertNotNull(report)
        assertEquals(42L, report!!.deviceId?.toLong())
        assertEquals(firmware, report.firmwareVersion)
        assertEquals(CfsErrorReport.BootError.ODOMETRY_FAILED, report.errorInfo?.bootError)
        assertEquals(CfsErrorReport.ResetCause.BROWN_OUT, report.errorInfo?.resetCause)
        assertEquals("Odometry failed", report.errorInfo?.bootLabel)
        assertEquals("Brown-out", report.errorInfo?.resetLabel)
        assertEquals(entries, report.entries)

        val pretty = report.document.formatPretty(
            logEntryFormatter = { entry ->
                if (entry.tag.toLong() == OdometryLogModel.LOG_TAG) {
                    OdometryLogFormatter.formatMessage(entry.code.toInt(), entry.value.toInt())
                } else {
                    "[tag=${entry.tag}]"
                }
            },
        )
        assertTrue(pretty.contains("Error {"))
        assertTrue(pretty.contains("Boot {"))
        assertTrue(pretty.contains("Reset {"))
        assertTrue(pretty.contains("Log {"))
        assertTrue(pretty.contains("Firmware {"))
        assertTrue(pretty.contains("LogEntries[3]"))
        assertTrue(pretty.contains("[Odometry] Load failed"))
    }

    @Test
    fun errorReportBootOnlyWithZeroLogEntriesMatchesExact25ByteWireSize() {
        val wire = CfsErrorReport.encode(
            entries = emptyList(),
            errorInfo = CfsErrorReport.ErrorInfo.of(boot = CfsErrorReport.BootError.CLOCK_INIT_FAILED),
        )
        // 1 (ver) + 11 (Id) + 8 (Error { Boot { Code } }) + 5 (Log { LogEntries[0] }) = 25 bytes exact.
        assertEquals(25, wire.size)

        val report = CfsErrorReport.parse(wire)
        assertNotNull(report)
        assertEquals(CfsErrorReport.BootError.CLOCK_INIT_FAILED, report!!.errorInfo?.bootError)
        assertNull(report.errorInfo?.resetCause)
        assertTrue(report.entries.isEmpty())
    }

    @Test
    fun errorReportPreservesUnknownFutureBootAndResetCodes() {
        val wire = CfsErrorReport.encode(
            entries = emptyList(),
            errorInfo = CfsErrorReport.ErrorInfo(bootCode = 99u, resetCode = 77u),
        )
        val report = CfsErrorReport.parse(wire)
        assertNotNull(report)
        assertNull(report!!.errorInfo?.bootError)
        assertNull(report.errorInfo?.resetCause)
        assertEquals("Boot #99", report.errorInfo?.bootLabel)
        assertEquals("Reset #77", report.errorInfo?.resetLabel)
    }

    @Test(expected = IllegalArgumentException::class)
    fun errorReportRejectsZeroEntriesWithoutErrorInfo() {
        CfsErrorReport.encode(entries = emptyList())
    }

    @Test
    fun arbitraryCfsDocumentWithLogEntriesIsRecognizedButNotErrorReport() {
        val entry = LogEntry(
            tag = ClockLogModel.LOG_TAG.toUInt(),
            instance = 1u,
            type = LogType.Warning,
            code = ClockLogModel.ClockResultEnum.Overflow.code.toUByte(),
            value = 0u,
        )
        val encoder = CompactFieldStreamEncoder()
        assertEquals(CfsResult.SUCCESS, encoder.writeVersion(1uL))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.DIAGNOSTIC))
        assertEquals(CfsResult.SUCCESS, encoder.writeLogEntry(entry))
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.finish())

        val parsed = CompactFieldStreamDocument.parse(encoder.toByteArray())
        assertTrue(parsed is CompactFieldStreamDocument.ParseResult.Valid)
        val doc = (parsed as CompactFieldStreamDocument.ParseResult.Valid).document

        assertNull(CfsErrorReport.fromDocument(doc))
        assertTrue(doc.hasLogEntries())
        assertEquals(listOf(entry), doc.collectLogEntries())
        assertTrue(doc.formatPretty().contains("LogEntries[1]"))
    }

    @Test
    fun errorReportSupportsVarargConsumerExtensions() {
        val fault = LogEntry(
            tag = OdometryLogModel.LOG_TAG.toUInt(),
            instance = 0u,
            type = LogType.Error,
            code = OdometryLogModel.OdometryErrorEnum.LoadFailed.code.toUByte(),
            value = 9u,
        )
        val consumerConceptId = CfsWireBand.CONSUMER_CONCEPT_BEGIN + 1uL
        val fieldA = 200
        val fieldB = 201

        val wire = CfsErrorReport.encode(
            entries = listOf(fault),
            deviceId = 77u,
            firmwareVersion = CfsErrorReport.FirmwareVersion(2uL, 1uL, 0uL),
            errorInfo = null,
            errorExtras = emptyList(),
            { enc ->
                assertEquals(CfsResult.SUCCESS, enc.beginStructure(CfsConcept.HARDWARE))
                assertEquals(CfsResult.SUCCESS, enc.writeUnsigned(CfsNumeric.CODE, 3uL))
                assertEquals(CfsResult.SUCCESS, enc.endStructure())
            },
            { enc ->
                assertEquals(CfsResult.SUCCESS, enc.beginStructure(CfsConcept.POWER))
                assertEquals(CfsResult.SUCCESS, enc.writeSigned(CfsNumeric.VOLTAGE_MILLIVOLTS, -125L))
                assertEquals(CfsResult.SUCCESS, enc.endStructure())
            },
            { enc ->
                assertEquals(CfsResult.SUCCESS, enc.beginStructure(consumerConceptId))
                assertEquals(CfsResult.SUCCESS, enc.writeUnsigned(fieldA, 300uL))
                assertEquals(CfsResult.SUCCESS, enc.writeSigned(fieldB, -42L))
                assertEquals(CfsResult.SUCCESS, enc.endStructure())
            },
        )

        val report = CfsErrorReport.parse(wire)
        assertNotNull(report)
        assertEquals(77L, report!!.deviceId?.toLong())
        assertEquals(CfsErrorReport.FirmwareVersion(2uL, 1uL, 0uL), report.firmwareVersion)
        assertEquals(listOf(fault), report.entries)
        assertTrue(report.errorExtraChildren.isEmpty())
        assertEquals(3, report.extraChildren.size)

        val hw = report.findExtraStructure(CfsConcept.HARDWARE)
        assertNotNull(hw)
        assertEquals(3L, hw!!.findFirstNumeric(CfsNumeric.CODE)?.asUnsigned()?.toLong())

        val power = report.findExtraStructure(CfsConcept.POWER)
        assertNotNull(power)
        assertEquals(-125L, power!!.findFirstNumeric(CfsNumeric.VOLTAGE_MILLIVOLTS)?.asSigned())

        val custom = report.findExtraStructure(consumerConceptId)
        assertNotNull(custom)
        val customNumerics = custom!!.children.filterIsInstance<CompactFieldStreamDocument.CfsNode.Numeric>()
        assertEquals(300L, customNumerics.first { it.code == fieldA }.asUnsigned()?.toLong())
        assertEquals(-42L, customNumerics.first { it.code == fieldB }.asSigned())
    }

    @Test
    fun errorReportSupportsErrorSectionExtensionsWithoutBootResetOrLogs() {
        val consumerFaultConceptId = CfsWireBand.CONSUMER_CONCEPT_BEGIN + 2uL

        val wire = CfsErrorReport.encode(
            entries = emptyList(),
            errorInfo = null,
            errorExtras = listOf(
                CfsErrorReport.Extension { enc ->
                    assertEquals(CfsResult.SUCCESS, enc.beginStructure(CfsConcept.HARDWARE))
                    assertEquals(CfsResult.SUCCESS, enc.writeUnsigned(CfsNumeric.CODE, 5uL))
                    assertEquals(CfsResult.SUCCESS, enc.endStructure())
                },
                CfsErrorReport.Extension { enc ->
                    assertEquals(CfsResult.SUCCESS, enc.beginStructure(consumerFaultConceptId))
                    assertEquals(CfsResult.SUCCESS, enc.writeUnsigned(200, 0x2AuL))
                    assertEquals(CfsResult.SUCCESS, enc.endStructure())
                },
            ),
        )

        val report = CfsErrorReport.parse(wire)
        assertNotNull(report)
        assertNull(report!!.errorInfo)
        assertTrue(report.entries.isEmpty())
        assertTrue(report.extraChildren.isEmpty())
        assertEquals(2, report.errorExtraChildren.size)

        val hwFault = report.findErrorExtraStructure(CfsConcept.HARDWARE)
        assertNotNull(hwFault)
        assertEquals(5L, hwFault!!.findFirstNumeric(CfsNumeric.CODE)?.asUnsigned()?.toLong())

        val customFault = report.findErrorExtraStructure(consumerFaultConceptId)
        assertNotNull(customFault)
        val faultNumerics = customFault!!.children.filterIsInstance<CompactFieldStreamDocument.CfsNode.Numeric>()
        assertEquals(0x2AL, faultNumerics.first { it.code == 200 }.asUnsigned()?.toLong())
    }

    @Test
    fun errorReportSupportsExtendingBothErrorSectionAndReportRoot() {
        val fault = LogEntry(
            tag = OdometryLogModel.LOG_TAG.toUInt(),
            instance = 0u,
            type = LogType.Error,
            code = OdometryLogModel.OdometryErrorEnum.LoadFailed.code.toUByte(),
            value = 4u,
        )
        val consumerConceptId = CfsWireBand.CONSUMER_CONCEPT_BEGIN + 3uL

        val wire = CfsErrorReport.encode(
            entries = listOf(fault),
            deviceId = 9u,
            errorInfo = CfsErrorReport.ErrorInfo.of(reset = CfsErrorReport.ResetCause.WATCHDOG),
            errorExtras = listOf(
                CfsErrorReport.Extension { enc ->
                    assertEquals(CfsResult.SUCCESS, enc.beginStructure(CfsConcept.HARDWARE))
                    assertEquals(CfsResult.SUCCESS, enc.writeUnsigned(CfsNumeric.CODE, 11uL))
                    assertEquals(CfsResult.SUCCESS, enc.endStructure())
                },
            ),
            extras = arrayOf(
                CfsErrorReport.Extension { enc ->
                    assertEquals(CfsResult.SUCCESS, enc.beginStructure(consumerConceptId))
                    assertEquals(CfsResult.SUCCESS, enc.writeSigned(201, -99L))
                    assertEquals(CfsResult.SUCCESS, enc.endStructure())
                },
            ),
        )

        val report = CfsErrorReport.parse(wire)
        assertNotNull(report)
        assertEquals(9L, report!!.deviceId?.toLong())
        assertNull(report.errorInfo?.bootError)
        assertEquals(CfsErrorReport.ResetCause.WATCHDOG, report.errorInfo?.resetCause)
        assertEquals(listOf(fault), report.entries)

        assertEquals(1, report.errorExtraChildren.size)
        val hwFault = report.findErrorExtraStructure(CfsConcept.HARDWARE)
        assertNotNull(hwFault)
        assertEquals(11L, hwFault!!.findFirstNumeric(CfsNumeric.CODE)?.asUnsigned()?.toLong())

        assertEquals(1, report.extraChildren.size)
        val rootExtra = report.findExtraStructure(consumerConceptId)
        assertNotNull(rootExtra)
        val rootNumerics = rootExtra!!.children.filterIsInstance<CompactFieldStreamDocument.CfsNode.Numeric>()
        assertEquals(-99L, rootNumerics.first { it.code == 201 }.asSigned())
    }

    @Test
    fun odometryAndClockLogFormattersDecodeCodes() {
        assertEquals("[Odometry] Load failed", OdometryLogFormatter.formatMessage(4, 0))
        assertEquals("[Odometry] Save failed (Val: 2)", OdometryLogFormatter.formatMessage(3, 2))
        assertEquals("[Clock] Read failed", ClockLogFormatter.formatMessage(5, 0))
        assertEquals("[Clock] Resource busy (Val: 1)", ClockLogFormatter.formatMessage(4, 1))
    }
}
