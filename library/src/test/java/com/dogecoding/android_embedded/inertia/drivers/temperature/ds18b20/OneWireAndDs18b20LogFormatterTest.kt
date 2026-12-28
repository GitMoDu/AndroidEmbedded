package com.dogecoding.android_embedded.inertia.drivers.temperature.ds18b20

import com.dogecoding.android_embedded.inertia.components.log.database.LogDbRecord
import com.dogecoding.android_embedded.inertia.components.log.model.LogType
import com.dogecoding.android_embedded.inertia.drivers.hardware_interface.one_wire.log.Model as OneWireModel
import com.dogecoding.android_embedded.inertia.drivers.hardware_interface.one_wire.log.OneWireLogFormatter
import com.dogecoding.android_embedded.inertia.drivers.temperature.ds18b20.log.Ds18b20LogFormatter
import com.dogecoding.android_embedded.inertia.drivers.temperature.ds18b20.log.Model as Ds18b20Model
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OneWireAndDs18b20LogFormatterTest {

    private fun record(tag: Long, type: LogType = LogType.Error, code: Int = 0, value: Int = 0): LogDbRecord {
        return LogDbRecord(
            bootId = 1L,
            recordId = 1L,
            crc = 0,
            dumpUtc = 0L,
            dumpUptime = 0L,
            uptimeMillis = 0L,
            overflows = 0,
            tag = tag,
            instance = 0,
            type = type.value.toInt(),
            code = code,
            value = value,
        )
    }

    @Test
    fun oneWireFormatterMatchesTagAndDecodesUartAndBitBangCodes() {
        val formatter = OneWireLogFormatter()
        assertTrue(formatter.canFormat(record(OneWireModel.LOG_TAG)))
        assertFalse(formatter.canFormat(record(Ds18b20Model.LOG_TAG)))

        assertEquals(
            "[1-Wire UART] ❌ Timeout (Reset)",
            OneWireLogFormatter.formatMessage(
                type = LogType.Error.value.toInt(),
                code = OneWireModel.ErrorEnum.Timeout.value,
                value = OneWireModel.OperationEnum.Reset.value,
            ),
        )

        assertEquals(
            "[1-Wire BitBang] ❌ Stuck Low (WriteByte)",
            OneWireLogFormatter.formatMessage(
                type = LogType.Error.value.toInt(),
                code = OneWireModel.BITBANG_CODE_OFFSET + OneWireModel.ErrorEnum.StuckLow.value,
                value = OneWireModel.OperationEnum.WriteByte.value,
            ),
        )

        assertEquals(
            "[1-Wire UART] ℹ️ Cancelled (ReadBit)",
            OneWireLogFormatter.formatMessage(
                type = LogType.Info.value.toInt(),
                code = OneWireModel.ErrorEnum.Cancelled.value,
                value = OneWireModel.OperationEnum.ReadBit.value,
            ),
        )

        assertEquals(
            "[1-Wire] ❌ Code 99 (Val: 2)",
            OneWireLogFormatter.formatMessage(
                type = LogType.Error.value.toInt(),
                code = 99,
                value = 2,
            ),
        )
    }

    @Test
    fun ds18b20FormatterMatchesTagAndDecodesErrorsWithUnderlyingBusError() {
        val formatter = Ds18b20LogFormatter()
        assertTrue(formatter.canFormat(record(Ds18b20Model.LOG_TAG)))
        assertFalse(formatter.canFormat(record(OneWireModel.LOG_TAG)))

        assertEquals(
            "[DS18B20] ❌ Transport Error (Bus: Unexpected Echo)",
            Ds18b20LogFormatter.formatMessage(
                type = LogType.Error.value.toInt(),
                code = Ds18b20Model.LogCodeEnum.Transport.value,
                value = OneWireModel.ErrorEnum.UnexpectedEcho.value,
            ),
        )

        assertEquals(
            "[DS18B20] ❌ No Presence (Bus: No Presence)",
            Ds18b20LogFormatter.formatMessage(
                type = LogType.Error.value.toInt(),
                code = Ds18b20Model.LogCodeEnum.NoPresence.value,
                value = OneWireModel.ErrorEnum.NoPresence.value,
            ),
        )

        assertEquals(
            "[DS18B20] ❌ Checksum",
            Ds18b20LogFormatter.formatMessage(
                type = LogType.Error.value.toInt(),
                code = Ds18b20Model.LogCodeEnum.Checksum.value,
                value = 0,
            ),
        )

        assertEquals(
            "[DS18B20] ℹ️ Cancelled",
            Ds18b20LogFormatter.formatMessage(
                type = LogType.Info.value.toInt(),
                code = Ds18b20Model.LogCodeEnum.Cancelled.value,
                value = 0,
            ),
        )
    }
}
