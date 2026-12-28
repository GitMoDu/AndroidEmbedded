package com.dogecoding.android_embedded.inertia.components.clock.log

import android.content.Context
import android.text.SpannableStringBuilder
import com.dogecoding.android_embedded.inertia.components.log.database.LogDbRecord
import com.dogecoding.android_embedded.inertia.components.log.format.TagLogFormatter

class ClockLogFormatter : TagLogFormatter(Model.LOG_TAG) {

    companion object {
        internal fun formatMessage(code: Int, value: Int): String {
            val label = when (Model.ClockResultEnum.fromInt(code)) {
                Model.ClockResultEnum.Success -> "OK"
                Model.ClockResultEnum.NotRunning -> "Not running"
                Model.ClockResultEnum.InvalidConfiguration -> "Invalid configuration"
                Model.ClockResultEnum.AlreadyRunning -> "Already running"
                Model.ClockResultEnum.ResourceBusy -> "Resource busy"
                Model.ClockResultEnum.ReadFailed -> "Read failed"
                Model.ClockResultEnum.SourceChanged -> "Source changed"
                Model.ClockResultEnum.Overflow -> "Overflow"
                null -> "Unknown Code($code)"
            }
            return if (value != 0) {
                "[Clock] $label (Val: $value)"
            } else {
                "[Clock] $label"
            }
        }
    }

    override fun format(context: Context, log: LogDbRecord): CharSequence =
        SpannableStringBuilder().append(formatMessage(log.code, log.value))
}
