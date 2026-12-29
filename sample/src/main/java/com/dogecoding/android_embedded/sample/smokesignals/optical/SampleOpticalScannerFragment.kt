package com.dogecoding.android_embedded.sample.smokesignals.optical

import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.dogecoding.android_embedded.R as LibraryR
import com.dogecoding.android_embedded.inertia.components.compact_field_stream.CompactFieldStreamDocument
import com.dogecoding.android_embedded.inertia.components.compact_field_stream.documents.CfsErrorReport
import com.dogecoding.android_embedded.inertia.components.log.InertiaLogFormatter
import com.dogecoding.android_embedded.inertia.components.log.format.LogFormatter
import com.dogecoding.android_embedded.inertia.components.log.model.LogEntry
import com.dogecoding.android_embedded.inertia.components.log.model.LogType
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.CapturedOpticalPacket
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.ui.OpticalScannerConfig
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.ui.OpticalScannerFragment
import com.dogecoding.android_embedded.sample.R
import com.dogecoding.android_embedded.sample.navigateBack
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class SamplePacketSeverity {
    NORMAL,
    WARNING,
    ERROR,
}

data class SamplePacketUiState(
    val headerText: String = "",
    val badgeText: String? = null,
    val logEntriesText: CharSequence? = null,
    val detailsText: String = "",
    val copyText: String = "",
    val severity: SamplePacketSeverity = SamplePacketSeverity.NORMAL,
    val hasPacket: Boolean = false,
)

class SamplePacketInspectorViewModel : ViewModel() {

    private val _packetState = MutableStateFlow(SamplePacketUiState())
    val packetState: StateFlow<SamplePacketUiState> = _packetState.asStateFlow()

    fun showPacket(
        headerText: String,
        badgeText: String?,
        logEntriesText: CharSequence?,
        detailsText: String,
        copyText: String,
        severity: SamplePacketSeverity,
    ) {
        _packetState.value = SamplePacketUiState(
            headerText = headerText,
            badgeText = badgeText,
            logEntriesText = logEntriesText,
            detailsText = detailsText,
            copyText = copyText,
            severity = severity,
            hasPacket = true,
        )
    }

    fun clear() {
        _packetState.value = SamplePacketUiState()
    }
}

/**
 * Sample firmware-bench scanner built on top of [OpticalScannerFragment].
 *
 * When a Layer 1 packet is captured, pauses live scanning and launches
 * [SamplePacketResultDialogFragment] to display the full Fletcher-16 wire metadata, auto-parsed
 * [CompactFieldStreamDocument] tree (with dedicated rendering for [CfsErrorReport] and any CFS
 * document containing a `LogEntries` field), printable UTF-8, and raw hex bytes in a scrollable,
 * copyable pop-up. Scanning resumes automatically when the pop-up is dismissed, and a top-bar
 * `LAST` chip lets the user reopen the most recent reading at any time.
 */
class SampleOpticalScannerFragment : OpticalScannerFragment() {

    private val inspectorViewModel: SamplePacketInspectorViewModel by viewModels()
    private var lastPacketButton: TextView? = null
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    override val scannerConfig: OpticalScannerConfig = OpticalScannerConfig(
        title = "SmokeSignals Optical Scanner",
        targetLabel = "SmokeSignals LEDs",
        targetLabelShort = "transmitter",
        debugReportTitle = "SmokeSignals Optical Debug",
        debugLogTag = "SmokeSignalsOptical",
        permissionRationale =
            "Camera permission is required to scan SmokeSignals Optical LEDs and screen strips.",
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        InertiaLogFormatter.registerAll()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        childFragmentManager.setFragmentResultListener(
            SamplePacketResultDialogFragment.RESULT_KEY,
            viewLifecycleOwner,
        ) { _, _ ->
            setScanningPaused(false)
            refreshScannerHud()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                inspectorViewModel.packetState.collect { state ->
                    lastPacketButton?.visibility = if (state.hasPacket) View.VISIBLE else View.GONE
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val showingResult =
            childFragmentManager.findFragmentByTag(SamplePacketResultDialogFragment.TAG) != null
        setScanningPaused(showingResult)
    }

    override fun onNavigateBack() {
        navigateBack()
    }

    override fun onConfigureTopBarActions(container: LinearLayout) {
        val ctx = requireContext()
        val density = resources.displayMetrics.density
        val padH = (8 * density).toInt()

        val lastButton = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                (30 * density).toInt(),
            ).apply {
                marginEnd = (4 * density).toInt()
            }
            setBackgroundResource(LibraryR.drawable.optical_scanner_bg_pill_chip)
            isClickable = true
            isFocusable = true
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(padH, 0, padH, 0)
            text = "LAST"
            contentDescription = getString(R.string.scanner_last_result)
            setTextColor(ContextCompat.getColor(ctx, LibraryR.color.optical_scanner_accent_cyan))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            visibility = if (inspectorViewModel.packetState.value.hasPacket) View.VISIBLE else View.GONE
            setOnClickListener {
                if (inspectorViewModel.packetState.value.hasPacket) {
                    showPacketResultDialog()
                }
            }
        }
        lastPacketButton = lastButton
        container.addView(lastButton)

        val resetButton = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                (30 * density).toInt(),
            ).apply {
                marginEnd = (4 * density).toInt()
            }
            setBackgroundResource(LibraryR.drawable.optical_scanner_bg_pill_chip)
            isClickable = true
            isFocusable = true
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(padH, 0, padH, 0)
            text = "RST"
            contentDescription = getString(R.string.scanner_reset)
            setTextColor(ContextCompat.getColor(ctx, LibraryR.color.optical_scanner_text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setOnClickListener {
                inspectorViewModel.clear()
                scannerViewModel.clearDebugBuffers()
            }
        }
        container.addView(resetButton)
    }

    override fun onPacketCaptured(
        packet: CapturedOpticalPacket,
        captureSequence: Long,
    ) {
        val ctx = requireContext()
        val ts = timeFormat.format(Date(packet.capturedAtEpochMs))
        val fletcher16 = if (packet.rawFrameBytes.size >= 2) {
            val n = packet.rawFrameBytes.size
            (packet.rawFrameBytes[n - 2].toInt() and 0xFF) or
                ((packet.rawFrameBytes[n - 1].toInt() and 0xFF) shl 8)
        } else {
            0
        }
        val header = String.format(
            Locale.US,
            "#%d @ %s • %s • %d B (%d B wire) • F16 0x%04X %s",
            captureSequence,
            ts,
            packet.profile.displayName,
            packet.payloadBytes.size,
            packet.rawFrameBytes.size,
            fletcher16,
            if (packet.linkCrcValid) "OK" else "FAIL",
        )

        var badgeText: String? = null
        var logEntriesText: CharSequence? = null
        var severity = if (packet.linkCrcValid) {
            SamplePacketSeverity.NORMAL
        } else {
            SamplePacketSeverity.ERROR
        }

        val details = buildString {
            append(
                String.format(
                    Locale.US,
                    "profile=%s (0x%02X)",
                    packet.profile.label,
                    packet.profile.modeByte,
                ),
            )
            packet.direction?.let { dir ->
                append("  dir=").append(dir.name)
            }

            val payload = packet.payloadBytes
            if (isPrintableAscii(payload)) {
                append("\nutf8: \"").append(String(payload, Charsets.UTF_8)).append('"')
            } else {
                when (val cfs = CompactFieldStreamDocument.parse(payload)) {
                    is CompactFieldStreamDocument.ParseResult.Valid -> {
                        val doc = cfs.document
                        val errorReport = CfsErrorReport.fromDocument(doc)
                        val logEntries = errorReport?.entries ?: doc.collectLogEntries()

                        if (errorReport != null) {
                            badgeText = buildErrorReportBadge(errorReport)
                            logEntriesText = if (logEntries.isNotEmpty()) {
                                formatHudLogEntries(ctx, logEntries)
                            } else {
                                null
                            }
                            severity = SamplePacketSeverity.ERROR
                        } else if (logEntries.isNotEmpty()) {
                            badgeText = "CFS LOG ENTRIES (${logEntries.size})"
                            logEntriesText = formatHudLogEntries(ctx, logEntries)
                            severity = maxSeverityOf(severity, logEntries)
                        }

                        append('\n').append(
                            doc.formatPretty(
                                logEntryFormatter = { entry ->
                                    LogFormatter.formatLogEntryText(ctx, entry)
                                },
                            ),
                        )
                    }

                    is CompactFieldStreamDocument.ParseResult.Invalid -> Unit
                }
            }
            append("\nhex: ").append(formatHex(payload))
        }

        val copyText = buildString {
            append(header)
            badgeText?.let { append('\n').append(it) }
            logEntriesText?.let { append('\n').append(it) }
            append('\n').append(details)
        }

        inspectorViewModel.showPacket(
            headerText = header,
            badgeText = badgeText,
            logEntriesText = logEntriesText,
            detailsText = details,
            copyText = copyText,
            severity = severity,
        )
        showPacketResultDialog()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        lastPacketButton = null
    }

    private fun showPacketResultDialog() {
        setScanningPaused(true)
        if (childFragmentManager.isStateSaved) return
        if (childFragmentManager.findFragmentByTag(SamplePacketResultDialogFragment.TAG) != null) {
            return
        }
        SamplePacketResultDialogFragment().show(
            childFragmentManager,
            SamplePacketResultDialogFragment.TAG,
        )
    }

    private fun buildErrorReportBadge(report: CfsErrorReport): String = buildString {
        append("ERROR REPORT")
        report.errorInfo?.bootLabel?.let { boot ->
            append(" • Boot: ").append(boot)
        }
        report.errorInfo?.resetLabel?.let { reset ->
            append(" • Reset: ").append(reset)
        }
        report.deviceId?.let { id ->
            append(" • Device #").append(id)
        }
        report.firmwareVersion?.let { fw ->
            append(" • v").append(fw)
        }
        if (report.entries.isNotEmpty()) {
            append(" • ").append(report.entries.size)
            append(if (report.entries.size == 1) " entry" else " entries")
        }
    }

    private fun formatHudLogEntries(context: Context, entries: List<LogEntry>): CharSequence {
        val builder = SpannableStringBuilder()
        entries.forEachIndexed { index, entry ->
            if (index > 0) builder.append('\n')
            val start = builder.length
            builder.append(LogFormatter.formatLogEntryText(context, entry))
            val colorRes = when (entry.type) {
                LogType.Error -> LibraryR.color.optical_scanner_accent_coral
                LogType.Warning -> LibraryR.color.optical_scanner_accent_amber
                LogType.Info -> LibraryR.color.optical_scanner_accent_cyan
                LogType.Debug -> LibraryR.color.optical_scanner_text_secondary
            }
            builder.setSpan(
                ForegroundColorSpan(ContextCompat.getColor(context, colorRes)),
                start,
                builder.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        return builder
    }

    private fun maxSeverityOf(
        current: SamplePacketSeverity,
        entries: List<LogEntry>,
    ): SamplePacketSeverity {
        if (current == SamplePacketSeverity.ERROR || entries.any { it.type == LogType.Error }) {
            return SamplePacketSeverity.ERROR
        }
        if (current == SamplePacketSeverity.WARNING || entries.any { it.type == LogType.Warning }) {
            return SamplePacketSeverity.WARNING
        }
        return SamplePacketSeverity.NORMAL
    }

    private fun isPrintableAscii(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            if (v !in 0x20..0x7E && v != '\n'.code && v != '\r'.code && v != '\t'.code) {
                return false
            }
        }
        return true
    }

    private fun formatHex(bytes: ByteArray): String =
        bytes.joinToString(" ") { b -> String.format(Locale.US, "%02X", b.toInt() and 0xFF) }
}
