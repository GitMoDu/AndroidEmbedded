package com.dogecoding.android_embedded.inertia.components.odometry

import com.dogecoding.android_embedded.inertia.components.date_time.TextDate
import com.dogecoding.android_embedded.inertia.components.optical_output.protocol.FourBFiveB
import com.dogecoding.android_embedded.inertia.components.optical_output.protocol.FramerEvent
import com.dogecoding.android_embedded.inertia.components.optical_output.protocol.OpticalPacketFramer
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class OpticalOdometryReportCodecTest {

    @Test
    fun buildAndParse_roundTripWithOdometryRecordAndErrorLog() {
        val base = OdometryBase(
            startDate = TextDate(2026, 12, 1),
            bootCounter = 42uL,
            upTimeSeconds = 86_400uL,
        )
        val extBytes = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val recordBytes = OdometryRecordCodec.encode(base = base, installationPayload = extBytes, version = 1)

        val payload = OpticalOdometryReportBuilder.buildPayload(
            installationId = 0x51554144L, // "QUAD"
            installationName = "Quad01",
            recordFormat = 0x0201,
            errorCode = 3,
            errorLog = "Brownout recovered",
            recordBytes = recordBytes,
        )

        val parsed = OpticalOdometryReportParser.parse(payload)
        assertThat(parsed).isInstanceOf(OpticalOdometryReportParser.ParseResult.Valid::class.java)
        val valid = parsed as OpticalOdometryReportParser.ParseResult.Valid

        assertThat(valid.metadata.protocolVersion).isEqualTo(OpticalOdometryReportProtocol.REPORT_VERSION)
        assertThat(valid.metadata.messageKind).isEqualTo(OpticalOdometryReportProtocol.ODOMETRY_MESSAGE)
        assertThat(valid.metadata.installationId).isEqualTo(0x51554144L)
        assertThat(valid.metadata.installationIdHex).isEqualTo("0x51554144")
        assertThat(valid.metadata.installationName).isEqualTo("Quad01")
        assertThat(valid.metadata.recordFormat).isEqualTo(0x0201)
        assertThat(valid.metadata.errorCode).isEqualTo(3)
        assertThat(valid.metadata.errorLog).isEqualTo("Brownout recovered")
        assertThat(valid.metadata.hasError).isTrue()
        assertThat(valid.recordBytes).isEqualTo(recordBytes)

        val recordResult = OdometryRecordParser.parse(valid.recordBytes)
        assertThat(recordResult).isInstanceOf(OdometryRecordParser.ParseResult.Valid::class.java)
        val validRecord = recordResult as OdometryRecordParser.ParseResult.Valid
        assertThat(validRecord.base).isEqualTo(base)
        assertThat(validRecord.installationPayload).isEqualTo(extBytes)
    }

    @Test
    fun wireVector_matchesFirmwareOpticalRecordAndReportLayout() {
        // Matches HallLampOpticalRecordTests.ino exact canonical little-endian byte vector
        val ext = byteArrayOf(
            0x28, 0x27, 0x26, 0x25, 0x24, 0x23, 0x22, 0x21,
            0x38, 0x37, 0x36, 0x35, 0x34, 0x33, 0x32, 0x31,
        )
        val encodedRecord = OdometryRecordCodec.encode(
            base = OdometryBase(
                startDate = TextDate(2026, 12, 1),
                bootCounter = 0x0102030405060708uL,
                upTimeSeconds = 0x1112131415161718uL,
            ),
            installationPayload = ext,
            version = 1,
        )
        val expectedRecord = byteArrayOf(
            0xEC.toByte(), 0xCA.toByte(), 0x9A.toByte(), 0xB5.toByte(), 1, 0, 0x24, 0,
            0xEA.toByte(), 7, 12, 1,
            8, 7, 6, 5, 4, 3, 2, 1,
            0x18, 0x17, 0x16, 0x15, 0x14, 0x13, 0x12, 0x11,
            0x28, 0x27, 0x26, 0x25, 0x24, 0x23, 0x22, 0x21,
            0x38, 0x37, 0x36, 0x35, 0x34, 0x33, 0x32, 0x31,
        )
        assertThat(encodedRecord).isEqualTo(expectedRecord)

        val frame = OpticalOdometryReportBuilder.buildOpticalFrameBytes(
            installationId = 0x48414C31L,
            installationName = "HallLamp",
            recordFormat = 0x0101,
            recordBytes = encodedRecord,
        )
        val framer = OpticalPacketFramer()
        for (b in frame) {
            framer.onSymbol((b.toInt() ushr 4) and 0x0F)
            framer.onSymbol(b.toInt() and 0x0F)
        }
        val complete = framer.onSymbol(FourBFiveB.TERMINATE_SYMBOL) as FramerEvent.PacketComplete
        assertThat(complete.linkCrcValid).isTrue()

        val parsed = OpticalOdometryReportParser.parse(complete.payloadBytes) as OpticalOdometryReportParser.ParseResult.Valid
        assertThat(parsed.metadata.installationId).isEqualTo(0x48414C31L)
        assertThat(parsed.metadata.installationName).isEqualTo("HallLamp")
        assertThat(parsed.metadata.recordFormat).isEqualTo(0x0101)
        assertThat(parsed.metadata.hasError).isFalse()
        assertThat(parsed.recordBytes).isEqualTo(expectedRecord)
    }

    @Test
    fun parse_rejectsInvalidHeadersLengthsAndUtf8() {
        assertThat(OpticalOdometryReportParser.parse(ByteArray(13)))
            .isInstanceOf(OpticalOdometryReportParser.ParseResult.Invalid::class.java)

        val validPayload = OpticalOdometryReportBuilder.buildPayload(
            installationId = 0x12345678L,
            installationName = "Drone",
            errorLog = "OK",
        )

        // Wrong version
        val badVer = validPayload.copyOf().also { it[0] = 99 }
        assertThat(OpticalOdometryReportParser.parse(badVer))
            .isInstanceOf(OpticalOdometryReportParser.ParseResult.Invalid::class.java)

        // Wrong kind
        val badKind = validPayload.copyOf().also { it[1] = 2 }
        assertThat(OpticalOdometryReportParser.parse(badKind))
            .isInstanceOf(OpticalOdometryReportParser.ParseResult.Invalid::class.java)

        // Truncated trailing byte
        assertThat(OpticalOdometryReportParser.parse(validPayload.copyOf(validPayload.size - 1)))
            .isInstanceOf(OpticalOdometryReportParser.ParseResult.Invalid::class.java)

        // Malformed UTF-8 in name
        val badUtf8Name = validPayload.copyOf().also {
            it[OpticalOdometryReportProtocol.BODY_HEADER_SIZE + 1] = 0xFF.toByte()
        }
        val badUtf8Result = OpticalOdometryReportParser.parse(badUtf8Name)
        assertThat(badUtf8Result).isInstanceOf(OpticalOdometryReportParser.ParseResult.Invalid::class.java)
        assertThat((badUtf8Result as OpticalOdometryReportParser.ParseResult.Invalid).reason).contains("UTF-8")
    }
}
