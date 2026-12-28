package com.dogecoding.android_embedded.inertia.drivers.temperature.ds18b20.log

import android.content.Context
import android.text.SpannableStringBuilder
import com.dogecoding.android_embedded.inertia.components.log.database.LogDbRecord
import com.dogecoding.android_embedded.inertia.components.log.format.TagLogFormatter
import com.dogecoding.android_embedded.inertia.components.log.model.LogType
import com.dogecoding.android_embedded.inertia.drivers.hardware_interface.one_wire.log.OneWireLogFormatter

class Ds18b20LogFormatter : TagLogFormatter(Model.LOG_TAG) {

    companion object {
        internal fun formatMessage(type: Int, code: Int, value: Int): String {
            val logCode = Model.LogCodeEnum.fromInt(code)

            val message = when (logCode) {
                Model.LogCodeEnum.None -> "OK"
                Model.LogCodeEnum.NoPresence -> "No Presence"
                Model.LogCodeEnum.NotReady -> "Not Ready"
                Model.LogCodeEnum.Checksum -> "Checksum"
                Model.LogCodeEnum.InvalidReading -> "Invalid Reading"
                Model.LogCodeEnum.Transport -> "Transport Error"
                Model.LogCodeEnum.Busy -> "Busy"
                Model.LogCodeEnum.Timeout -> "Timeout"
                Model.LogCodeEnum.Cancelled -> "Cancelled"
                Model.LogCodeEnum.InvalidConfiguration -> "Bad Config"
                null -> "Code $code"
            }

            val prefix = when (type) {
                LogType.Error.value.toInt() -> "❌ "
                LogType.Warning.value.toInt() -> "⚠️ "
                LogType.Info.value.toInt() -> "ℹ️ "
                else -> ""
            }

            val suffix = when {
                value == 0 -> ""
                logCode == Model.LogCodeEnum.Transport || logCode == Model.LogCodeEnum.NoPresence ->
                    " (Bus: ${OneWireLogFormatter.decodeError(value)})"
                else -> " (Val: $value)"
            }

            return "[DS18B20] $prefix$message$suffix"
        }
    }

    override fun format(context: Context, log: LogDbRecord): CharSequence {
        return SpannableStringBuilder().append(formatMessage(log.type, log.code, log.value))
    }
}
