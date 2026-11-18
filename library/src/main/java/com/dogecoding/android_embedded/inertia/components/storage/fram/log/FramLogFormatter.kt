package com.dogecoding.android_embedded.inertia.components.storage.fram.log

import android.content.Context
import android.text.SpannableStringBuilder
import com.dogecoding.android_embedded.inertia.components.log.database.LogDbRecord
import com.dogecoding.android_embedded.inertia.components.log.format.TagLogFormatter

class FramLogFormatter : TagLogFormatter(Model.LOG_TAG) {

    override fun format(context: Context, log: LogDbRecord): CharSequence {
        val builder = SpannableStringBuilder()
        builder.append("[FRAM] ")

        val logCode = Model.LogCodeEnum.entries.getOrNull(log.code)
        val message = when (logCode) {
            Model.LogCodeEnum.Unavailable -> "❌ Unavailable"
            Model.LogCodeEnum.RepositoryStartFailed -> "❌ RepositoryStartFailed"
            Model.LogCodeEnum.LogStartFailed -> "❌ LogStartFailed"
            Model.LogCodeEnum.DefaultCalibrationWriteFailed -> "❌ DefaultCalibrationWriteFailed"
            null -> "Unknown Code(${log.code})"
        }

        builder.append(message)
        return builder
    }
}
