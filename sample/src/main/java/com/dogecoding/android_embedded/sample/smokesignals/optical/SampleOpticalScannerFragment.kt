package com.dogecoding.android_embedded.sample.smokesignals.optical

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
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
import com.dogecoding.android_embedded.sample.databinding.ViewSamplePacketCardBinding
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
    val isVisible: Boolean = false,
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
            isVisible = true,
        )
    }

    fun clear() {
        _packetState.value = SamplePacketUiState()
    }
}

/**
 * Sample firmware-bench scanner built on top of [OpticalScannerFragment].
 *
 * Adds a raw Layer 1 packet inspector card (Fletcher-16 wire metadata, auto-parsed
 * [CompactFieldStreamDocument] tree with dedicated rendering for [CfsErrorReport] and any CFS
 * document containing a `LogEntries` field, printable UTF-8, plus selectable hex bytes) and a
 * top-bar `RST` action to clear debug buffers and the packet card.
 */
class SampleOpticalScannerFragment : OpticalScannerFragment() {

    private val inspectorViewModel: SamplePacketInspectorViewModel by viewModels()
    private var packetCardBinding: ViewSamplePacketCardBinding? = null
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
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                inspectorViewModel.packetState.collect { state ->
                    renderPacketCard(state)
                }
            }
        }
    }

    override fun onNavigateBack() {
        navigateBack()
    }

    override fun onConfigureTopBarActions(container: LinearLayout) {
        val ctx = requireContext()
        val density = resources.displayMetrics.density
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
            val padH = (8 * density).toInt()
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

    override fun onCreateCaptureCardView(
        inflater: LayoutInflater,
        container: ViewGroup,
    ): View {
        val cardBinding = ViewSamplePacketCardBinding.inflate(inflater, container, false)
        packetCardBinding = cardBinding

        cardBinding.btnDismissPacket.setOnClickListener {
            inspectorViewModel.clear()
        }
        cardBinding.btnCopyPacket.setOnClickListener {
            val state = inspectorViewModel.packetState.value
            if (!state.isVisible) return@setOnClickListener
            val clipboard =
                requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(
                ClipData.newPlainText(
                    "SmokeSignals Packet",
                    state.copyText,
                ),
            )
            Toast.makeText(requireContext(), "Packet copied to clipboard", Toast.LENGTH_SHORT).show()
        }
        return cardBinding.root
    }

    override fun isCaptureCardVisible(): Boolean = inspectorViewModel.packetState.value.isVisible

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
    }

    override fun onDestroyView() {
        super.onDestroyView()
        packetCardBinding = null
    }

    private fun renderPacketCard(state: SamplePacketUiState) {
        val cardBinding = packetCardBinding ?: return
        if (state.isVisible) {
            val ctx = cardBinding.root.context
            val accentColorRes = when (state.severity) {
                SamplePacketSeverity.ERROR -> LibraryR.color.optical_scanner_accent_coral
                SamplePacketSeverity.WARNING -> LibraryR.color.optical_scanner_accent_amber
                SamplePacketSeverity.NORMAL -> LibraryR.color.optical_scanner_accent_green
            }
            val accentColor = ContextCompat.getColor(ctx, accentColorRes)

            cardBinding.cardPacketInspector.strokeColor = accentColor
            cardBinding.tvPacketSummaryHeader.setTextColor(accentColor)
            cardBinding.tvPacketSummaryHeader.text = state.headerText

            if (state.badgeText != null) {
                cardBinding.tvPacketBadge.setTextColor(accentColor)
                cardBinding.tvPacketBadge.text = state.badgeText
                cardBinding.tvPacketBadge.visibility = View.VISIBLE
            } else {
                cardBinding.tvPacketBadge.visibility = View.GONE
            }

            if (state.logEntriesText != null) {
                cardBinding.tvPacketLogEntries.text = state.logEntriesText
                cardBinding.tvPacketLogEntries.visibility = View.VISIBLE
            } else {
                cardBinding.tvPacketLogEntries.visibility = View.GONE
            }

            cardBinding.tvPacketDetails.text = state.detailsText
            cardBinding.cardPacketInspector.visibility = View.VISIBLE
        } else {
            cardBinding.cardPacketInspector.visibility = View.GONE
        }
        refreshScannerHud()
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
