package com.dogecoding.android_embedded.inertia.drivers.distance.vl6180x.log

import android.content.Context
import android.text.SpannableStringBuilder
import com.dogecoding.android_embedded.inertia.components.log.database.LogDbRecord
import com.dogecoding.android_embedded.inertia.components.log.format.TagLogFormatter
import com.dogecoding.android_embedded.inertia.components.log.model.LogType

class Vl6180xLogFormatter : TagLogFormatter(Model.LOG_TAG) {

    companion object {
        fun decodeRangeStatus(status: Int): String {
            val rangeStatus = Model.RangeStatusEnum.fromInt(status)
            return when (rangeStatus) {
                Model.RangeStatusEnum.Valid -> "Valid"
                Model.RangeStatusEnum.VcselContinuityTest -> "VCSEL Cont"
                Model.RangeStatusEnum.VcselWatchdogTest -> "VCSEL WD Test"
                Model.RangeStatusEnum.VcselWatchdog -> "VCSEL WD"
                Model.RangeStatusEnum.Pll1Lock -> "PLL1 Lock"
                Model.RangeStatusEnum.Pll2Lock -> "PLL2 Lock"
                Model.RangeStatusEnum.EarlyConvergenceEstimate -> "Early Conv"
                Model.RangeStatusEnum.MaxConvergence -> "Max Conv"
                Model.RangeStatusEnum.NoTargetIgnore -> "No Target"
                Model.RangeStatusEnum.Reserved9 -> "Reserved 9"
                Model.RangeStatusEnum.Reserved10 -> "Reserved 10"
                Model.RangeStatusEnum.MaxSignalToNoiseRatio -> "Low SNR"
                Model.RangeStatusEnum.RawRangingUnderflow -> "Raw Underflow"
                Model.RangeStatusEnum.RawRangingOverflow -> "Raw Overflow"
                Model.RangeStatusEnum.RangingUnderflow -> "Underflow"
                Model.RangeStatusEnum.RangingOverflow -> "Overflow"
                Model.RangeStatusEnum.NoReading -> "No Reading"
                null -> "Status $status"
            }
        }
    }

    override fun format(context: Context, log: LogDbRecord): CharSequence {
        val builder = SpannableStringBuilder()
        builder.append("[VL6180X] ")

        val logCode = Model.LogCodeEnum.entries.getOrNull(log.code)
        val isError = log.type == LogType.Error.value.toInt()

        val message = when (logCode) {
            Model.LogCodeEnum.None -> "OK"
            Model.LogCodeEnum.InvalidConfiguration -> "Bad Config"
            Model.LogCodeEnum.I2c -> "I2C Error"
            Model.LogCodeEnum.WrongModel -> "Wrong Model"
            Model.LogCodeEnum.NotReady -> "Not Ready"
            Model.LogCodeEnum.Timeout -> "Timeout"
            Model.LogCodeEnum.SensorStatus -> decodeRangeStatus(log.value)
            Model.LogCodeEnum.Interrupt -> "Interrupt"
            Model.LogCodeEnum.UnexpectedReset -> "Reset"
            Model.LogCodeEnum.AddressChangeWhileRunning -> "Addr Changed"
            null -> "Code ${log.code}"
        }

        val prefix = when {
            logCode == Model.LogCodeEnum.SensorStatus && !isError -> "ℹ️ "
            isError -> "❌ "
            log.type == LogType.Warning.value.toInt() -> "⚠️ "
            else -> ""
        }

        builder.append(prefix).append(message)

        if (logCode != Model.LogCodeEnum.SensorStatus && log.value != 0) {
            builder.append(" (Val: ${log.value})")
        }

        return builder
    }
}
