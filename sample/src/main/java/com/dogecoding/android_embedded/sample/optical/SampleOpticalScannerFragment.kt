package com.dogecoding.android_embedded.sample.optical

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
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
import com.dogecoding.android_embedded.inertia.components.odometry.OdometryRecordParser
import com.dogecoding.android_embedded.inertia.components.optical_output.protocol.CapturedOpticalPacket
import com.dogecoding.android_embedded.inertia.components.optical_output.ui.OpticalScannerConfig
import com.dogecoding.android_embedded.inertia.components.optical_output.ui.OpticalScannerFragment
import com.dogecoding.android_embedded.sample.R
import com.dogecoding.android_embedded.sample.databinding.ViewSamplePacketCardBinding
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SamplePacketUiState(
    val headerText: String = "",
    val detailsText: String = "",
    val isVisible: Boolean = false,
)

class SamplePacketInspectorViewModel : ViewModel() {

    private val _packetState = MutableStateFlow(SamplePacketUiState())
    val packetState: StateFlow<SamplePacketUiState> = _packetState.asStateFlow()

    fun showPacket(headerText: String, detailsText: String) {
        _packetState.value = SamplePacketUiState(
            headerText = headerText,
            detailsText = detailsText,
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
 * [OdometryRecordParser] summary or printable UTF-8, and selectable hex bytes) plus a top-bar
 * `RST` action to clear debug buffers and the packet card.
 */
class SampleOpticalScannerFragment : OpticalScannerFragment() {

    private val inspectorViewModel: SamplePacketInspectorViewModel by viewModels()
    private var packetCardBinding: ViewSamplePacketCardBinding? = null
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    override val scannerConfig: OpticalScannerConfig = OpticalScannerConfig(
        title = "OpticalOutput Scanner",
        targetLabel = "OpticalOutput LEDs",
        targetLabelShort = "transmitter",
        debugReportTitle = "OpticalOutput Scanner Debug",
        debugLogTag = "OpticalScanner",
        permissionRationale =
            "Camera permission is required to scan OpticalOutput LEDs and screen strips.",
    )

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
        requireActivity().finish()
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
                    "OpticalOutput Packet",
                    "${state.headerText}\n${state.detailsText}",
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
            when (val odo = OdometryRecordParser.parse(payload)) {
                is OdometryRecordParser.ParseResult.Valid -> {
                    val h = odo.header
                    val b = odo.base
                    append(
                        String.format(
                            Locale.US,
                            "\n[VersionedRecord v%d size=%d B CRC32=0x%08X OK]",
                            h.version,
                            h.payloadSize,
                            h.checksum.toInt(),
                        ),
                    )
                    append(
                        String.format(
                            Locale.US,
                            "\nOdometryBase: start=%04d-%02d-%02d  boots=%s  uptime=%ss  ext=%d B",
                            b.startDate.year,
                            b.startDate.month,
                            b.startDate.day,
                            b.bootCounter.toString(),
                            b.upTimeSeconds.toString(),
                            odo.installationPayload.size,
                        ),
                    )
                }

                is OdometryRecordParser.ParseResult.Invalid -> {
                    if (isPrintableAscii(payload)) {
                        append("\nutf8: \"").append(String(payload, Charsets.UTF_8)).append('"')
                    }
                }
            }
            append("\nhex: ").append(formatHex(payload))
        }

        inspectorViewModel.showPacket(headerText = header, detailsText = details)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        packetCardBinding = null
    }

    private fun renderPacketCard(state: SamplePacketUiState) {
        val cardBinding = packetCardBinding ?: return
        if (state.isVisible) {
            cardBinding.tvPacketSummaryHeader.text = state.headerText
            cardBinding.tvPacketDetails.text = state.detailsText
            cardBinding.cardPacketInspector.visibility = View.VISIBLE
        } else {
            cardBinding.cardPacketInspector.visibility = View.GONE
        }
        refreshScannerHud()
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
