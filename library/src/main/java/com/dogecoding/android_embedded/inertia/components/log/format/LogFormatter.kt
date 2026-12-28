package com.dogecoding.android_embedded.inertia.components.log.format

import android.content.Context
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import androidx.core.content.ContextCompat
import com.dogecoding.android_embedded.R
import com.dogecoding.android_embedded.inertia.components.log.database.LogDbRecord
import com.dogecoding.android_embedded.inertia.components.log.model.LogEntry
import com.dogecoding.android_embedded.inertia.components.log.model.LogType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class LogFormatter {

    companion object {
        private val customFormatters = mutableListOf<LogEntryFormatter>()

        fun registerFormatter(formatter: LogEntryFormatter) {
            if (!customFormatters.contains(formatter)) {
                customFormatters.add(0, formatter) // Add to front so app-level can override lib-level
            }
        }

        private fun findCustomFormatter(log: LogDbRecord): LogEntryFormatter? {
            return customFormatters.find { it.canFormat(log) }
        }

        private val sdf = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).apply {
            timeZone = TimeZone.getDefault()
        }

        private fun LogEntry.toSyntheticDbRecord(): LogDbRecord =
            LogDbRecord(
                bootId = 0L,
                recordId = 0L,
                crc = 0,
                dumpUtc = 0L,
                dumpUptime = 0L,
                uptimeMillis = 0L,
                overflows = 0,
                tag = tag.toLong(),
                instance = instance.toInt(),
                type = type.value.toInt(),
                code = code.toInt(),
                value = value.toInt(),
            )

        private fun formatContent(context: Context, log: LogDbRecord): CharSequence =
            findCustomFormatter(log)?.format(context, log)
                ?: String.format(
                    Locale.US,
                    "[%d:%d] Code(%d) Val(%d)",
                    log.tag, log.instance, log.code, log.value
                )

        private fun colorForType(context: Context, type: LogType): Int =
            when (type) {
                LogType.Error -> ContextCompat.getColor(context, R.color.log_text_error)
                LogType.Warning -> ContextCompat.getColor(context, R.color.log_text_warning)
                LogType.Info -> ContextCompat.getColor(context, R.color.log_text_info)
                LogType.Debug -> ContextCompat.getColor(context, R.color.log_text_debug)
            }

        fun formatLogEntry(context: Context, log: LogDbRecord): CharSequence {
            val time = sdf.format(Date(log.getInferredUtc()))
            val spannable = SpannableStringBuilder().append("[$time] ")
            spannable.append(formatContent(context, log))

            val color = colorForType(context, LogType.fromUByte(log.type.toUByte()))
            spannable.setSpan(
                ForegroundColorSpan(color),
                0,
                spannable.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            return spannable
        }

        /**
         * Formats a standalone compact [LogEntry] (e.g., from a CFS `LogEntries` field or
         * `ErrorReport`) without a database timestamp, reusing all registered [LogEntryFormatter]s
         * and applying severity coloring.
         */
        fun formatLogEntry(context: Context, entry: LogEntry): CharSequence {
            val synthetic = entry.toSyntheticDbRecord()
            val spannable = SpannableStringBuilder()
                .append("[${entry.type.name.uppercase(Locale.US)}] ")
                .append(formatContent(context, synthetic))

            val color = colorForType(context, entry.type)
            spannable.setSpan(
                ForegroundColorSpan(color),
                0,
                spannable.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            return spannable
        }

        /**
         * Formats a standalone compact [LogEntry] as plain text using registered
         * [LogEntryFormatter]s (without color spans).
         */
        fun formatLogEntryText(context: Context, entry: LogEntry): String =
            "[${entry.type.name.uppercase(Locale.US)}] ${formatContent(context, entry.toSyntheticDbRecord())}"

        fun formatLogEntries(context: Context, entries: List<LogEntry>): CharSequence {
            val builder = SpannableStringBuilder()
            entries.forEachIndexed { index, entry ->
                if (index > 0) builder.append('\n')
                builder.append(formatLogEntry(context, entry))
            }
            return builder
        }

        fun formatLogs(context: Context, logs: List<LogDbRecord>): CharSequence {
            val builder = SpannableStringBuilder()
            logs.forEach { log ->
                builder.append(formatLogEntry(context, log))
            }
            return builder
        }
    }
}
