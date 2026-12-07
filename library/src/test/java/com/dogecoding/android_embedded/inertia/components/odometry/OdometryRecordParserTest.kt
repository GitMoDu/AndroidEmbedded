package com.dogecoding.android_embedded.inertia.components.odometry

import com.dogecoding.android_embedded.inertia.components.core.checksum.Fletcher32
import com.dogecoding.android_embedded.inertia.components.date_time.TextDate
import com.dogecoding.android_embedded.inertia.components.optical_output.protocol.FourBFiveB
import com.dogecoding.android_embedded.inertia.components.optical_output.protocol.FramerEvent
import com.dogecoding.android_embedded.inertia.components.optical_output.protocol.OpticalOutputProtocol
import com.dogecoding.android_embedded.inertia.components.optical_output.protocol.OpticalPacketFramer
import com.dogecoding.android_embedded.inertia.components.storage.versioned_record.VersionedRecordHeader
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(JUnit4::class)
class OdometryRecordParserTest {

    @Test
    fun parse_validVersionedRecord_decodesHeaderBaseAndInstallationPayload() {
        val installationPayload = byteArrayOf(0x10, 0x20, 0x30, 0x40)
        val recordBytes = buildValidRecordBytes(
            version = 1,
            year = 2026,
            month = 12,
            day = 1,
            bootCounter = 42uL,
            upTimeSeconds = 86_400uL,
            installationPayload = installationPayload,
        )

        val result = OdometryRecordParser.parse(recordBytes)
        assertThat(result).isInstanceOf(OdometryRecordParser.ParseResult.Valid::class.java)

        val valid = result as OdometryRecordParser.ParseResult.Valid
        assertThat(valid.header.version).isEqualTo(1)
        assertThat(valid.header.payloadSize).isEqualTo(OdometryBase.PACKED_BYTE_SIZE + installationPayload.size)
        assertThat(valid.base.startDate).isEqualTo(TextDate(2026, 12, 1))
        assertThat(valid.base.bootCounter).isEqualTo(42uL)
        assertThat(valid.base.upTimeSeconds).isEqualTo(86_400uL)
        assertThat(valid.installationPayload).isEqualTo(installationPayload)
    }

    @Test
    fun parse_corruptedPayloadByte_failsFletcher32Check() {
        val recordBytes = buildValidRecordBytes(
            version = 1,
            year = 2026,
            month = 12,
            day = 1,
            bootCounter = 7uL,
            upTimeSeconds = 120uL,
            installationPayload = ByteArray(0),
        )
        // Flip one bit in bootCounter
        recordBytes[12] = (recordBytes[12].toInt() xor 0x01).toByte()

        val result = OdometryRecordParser.parse(recordBytes)
        assertThat(result).isInstanceOf(OdometryRecordParser.ParseResult.Invalid::class.java)
    }

    @Test
    fun packetFramer_framedRecord_roundTripsWithValidCrc() {
        val recordBytes = buildValidRecordBytes(
            version = 1,
            year = 2026,
            month = 12,
            day = 1,
            bootCounter = 5uL,
            upTimeSeconds = 3600uL,
            installationPayload = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8),
        )
        val frame = OpticalOutputProtocol.encodeFrameBytes(recordBytes)

        val framer = OpticalPacketFramer()
        var completed: FramerEvent.PacketComplete? = null
        for (b in frame) {
            val hi = (b.toInt() ushr 4) and 0x0F
            val lo = b.toInt() and 0x0F
            assertThat(framer.onSymbol(hi)).isInstanceOf(FramerEvent.Receiving::class.java)
            assertThat(framer.onSymbol(lo)).isInstanceOf(FramerEvent.Receiving::class.java)
        }
        val endEvent = framer.onSymbol(FourBFiveB.TERMINATE_SYMBOL)
        if (endEvent is FramerEvent.PacketComplete) {
            completed = endEvent
        }

        assertThat(completed).isNotNull()
        assertThat(completed!!.linkCrcValid).isTrue()
        assertThat(completed.payloadBytes).isEqualTo(recordBytes)
    }

    private fun buildValidRecordBytes(
        version: Int,
        year: Int,
        month: Int,
        day: Int,
        bootCounter: ULong,
        upTimeSeconds: ULong,
        installationPayload: ByteArray,
    ): ByteArray {
        val dataSize = OdometryBase.PACKED_BYTE_SIZE + installationPayload.size
        val totalSize = VersionedRecordHeader.BYTE_SIZE + dataSize
        val buffer = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(0) // placeholder checksum
        buffer.putShort(version.toShort())
        buffer.putShort(dataSize.toShort())
        buffer.putShort(year.toShort())
        buffer.put(month.toByte())
        buffer.put(day.toByte())
        buffer.putLong(bootCounter.toLong())
        buffer.putLong(upTimeSeconds.toLong())
        buffer.put(installationPayload)

        val bytes = buffer.array()
        val checksum = Fletcher32.compute(bytes, offset = 4, length = bytes.size - 4)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(0, checksum.toInt())
        return bytes
    }
}
