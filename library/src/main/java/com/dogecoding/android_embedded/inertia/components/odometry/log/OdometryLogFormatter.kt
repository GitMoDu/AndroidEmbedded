package com.dogecoding.android_embedded.inertia.components.odometry.log

import android.content.Context
import android.text.SpannableStringBuilder
import com.dogecoding.android_embedded.inertia.components.log.database.LogDbRecord
import com.dogecoding.android_embedded.inertia.components.log.format.TagLogFormatter

class OdometryLogFormatter : TagLogFormatter(Model.LOG_TAG) {

    companion object {
        internal fun formatMessage(code: Int, value: Int): String {
            val label = when (Model.OdometryErrorEnum.fromInt(code)) {
                Model.OdometryErrorEnum.None -> "OK"
                Model.OdometryErrorEnum.InvalidOdometryStartDate -> "Invalid start date"
                Model.OdometryErrorEnum.SaveRequestFailed -> "Save request failed"
                Model.OdometryErrorEnum.SaveFailed -> "Save failed"
                Model.OdometryErrorEnum.LoadFailed -> "Load failed"
                Model.OdometryErrorEnum.UnsupportedVersion -> "Unsupported record version"
                Model.OdometryErrorEnum.InvalidRecord -> "Invalid record"
                Model.OdometryErrorEnum.MigrationFailed -> "Migration failed"
                null -> "Unknown Code($code)"
            }
            return if (value != 0) {
                "[Odometry] $label (Val: $value)"
            } else {
                "[Odometry] $label"
            }
        }
    }

    override fun format(context: Context, log: LogDbRecord): CharSequence =
        SpannableStringBuilder().append(formatMessage(log.code, log.value))
}
