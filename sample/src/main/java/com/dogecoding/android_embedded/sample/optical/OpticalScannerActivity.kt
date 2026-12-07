package com.dogecoding.android_embedded.sample.optical

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.dogecoding.android_embedded.inertia.components.odometry.OdometryRecordParser
import com.dogecoding.android_embedded.inertia.components.optical_output.camera.CameraCaptureController
import com.dogecoding.android_embedded.inertia.components.optical_output.camera.CameraConfig
import com.dogecoding.android_embedded.inertia.components.optical_output.camera.CameraTelemetry
import com.dogecoding.android_embedded.inertia.components.optical_output.protocol.CapturedOpticalPacket
import com.dogecoding.android_embedded.inertia.components.optical_output.protocol.DiscoveryStage
import com.dogecoding.android_embedded.inertia.components.optical_output.protocol.OpticalReceiverPipeline
import com.dogecoding.android_embedded.inertia.components.optical_output.protocol.ReceiverPipelineState
import com.dogecoding.android_embedded.inertia.components.optical_output.protocol.ReceiverStatus
import com.dogecoding.android_embedded.inertia.components.optical_output.protocol.ScannerEventKind
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.DetectedBitDirection
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.OpticalStripTracker
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.RoiBlobSampler
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.TrackingStatus
import com.dogecoding.android_embedded.sample.R
import com.dogecoding.android_embedded.sample.databinding.ActivityOpticalScannerBinding
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Standalone generic `Inertia::Components::OpticalOutput` receiver showcase.
 *
 * Demonstrates minimal end-to-end wiring of [CameraCaptureController], [OpticalReceiverPipeline],
 * [OpticalStripTracker], [RoiBlobSampler], and [com.dogecoding.android_embedded.inertia.components.optical_output.view.BlobOverlayView]
 * without any application-specific database or record schema coupling.
 */
class OpticalScannerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityOpticalScannerBinding

    private lateinit var pipeline: OpticalReceiverPipeline
    private lateinit var cameraController: CameraCaptureController

    private var cameraBound: Boolean = false
    private var debugVisible: Boolean = false
    private var isUpdatingSeekBar: Boolean = false
    private var isUserDraggingExposure: Boolean = false
    private var lastCaptureSequenceSeen: Long = 0L
    private var lastDiscoveryStage: DiscoveryStage = DiscoveryStage.SEEK_DISCOVERY
    private var crcFailures: Int = 0
    private var frameFailures: Int = 0
    private var lastErrorSummary: String = ""

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val requestCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            binding.permissionContainer.visibility = View.GONE
            startCamera()
        } else {
            binding.permissionContainer.visibility = View.VISIBLE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityOpticalScannerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyInsets()
        setupPipeline()
        setupControls()
        observeState()

        if (hasCameraPermission()) {
            startCamera()
        } else {
            binding.permissionContainer.visibility = View.VISIBLE
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        cameraController.shutdown()
        super.onDestroy()
    }

    private fun applyInsets() {
        val topPad = binding.topBar.paddingTop
        val bottomPad = binding.bottomPanel.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.scannerRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topBar.setPadding(
                binding.topBar.paddingLeft,
                topPad + bars.top,
                binding.topBar.paddingRight,
                binding.topBar.paddingBottom,
            )
            binding.bottomPanel.setPadding(
                binding.bottomPanel.paddingLeft,
                binding.bottomPanel.paddingTop,
                binding.bottomPanel.paddingRight,
                bottomPad + bars.bottom,
            )
            insets
        }
    }

    private fun setupPipeline() {
        pipeline = OpticalReceiverPipeline(
            blobSampler = RoiBlobSampler(autoAdaptive = true),
            blobDetector = OpticalStripTracker(),
            onExposureLockRequested = { locked ->
                if (::cameraController.isInitialized) {
                    cameraController.setExposureLocked(locked)
                }
            },
            onSeekExposureHint = { peakNorm, medianNorm, allowAdjust, timestampNs ->
                if (::cameraController.isInitialized) {
                    cameraController.updateSeekExposureHint(
                        framePeakNorm = peakNorm,
                        frameMedianNorm = medianNorm,
                        allowAdjust = allowAdjust,
                        timestampNs = timestampNs,
                    )
                }
            },
            onDebugLog = { msg -> Log.i("OpticalScanner", msg) },
            alwaysBuildDebugTelemetry = false,
        )
        cameraController = CameraCaptureController(
            onLuminanceFrame = { frame -> pipeline.onFrame(frame) },
        )
    }

    private fun setupControls() {
        binding.backButton.setOnClickListener { finish() }

        binding.grantPermissionButton.setOnClickListener {
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }

        binding.debugButton.setOnClickListener {
            debugVisible = !debugVisible
            binding.debugButton.text = getString(
                if (debugVisible) R.string.scanner_debug_on else R.string.scanner_debug_off,
            )
            binding.debugHudText.visibility = if (debugVisible) View.VISIBLE else View.GONE
            pipeline.debugLoggingEnabled = debugVisible
        }

        binding.resetButton.setOnClickListener {
            crcFailures = 0
            frameFailures = 0
            lastErrorSummary = ""
            lastCaptureSequenceSeen = 0L
            pipeline.clearDebugHistory()
            binding.packetSummaryHeaderText.text = getString(R.string.scanner_waiting_packet)
            binding.packetDetailsText.text = ""
        }

        binding.zoomButton.setOnClickListener {
            val available = cameraController.telemetry.value.availableZoomFactors
            if (available.size > 1) {
                val current = cameraController.telemetry.value.zoomFactor
                val nextIndex = (available.indexOf(current) + 1) % available.size
                cameraController.setIntegerZoom(available[nextIndex])
            }
        }

        binding.shutterSeekBar.max = CameraConfig.EXPOSURE_PRESETS.lastIndex
        binding.shutterSeekBar.progress = CameraConfig.DEFAULT_EXPOSURE_PRESET_INDEX
        binding.shutterSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || isUpdatingSeekBar) return
                val t = cameraController.telemetry.value
                if (t.supportsManualExposure) {
                    cameraController.setManualExposurePreset(
                        progress.coerceIn(0, CameraConfig.EXPOSURE_PRESETS.lastIndex),
                    )
                } else {
                    val evRange = t.exposureCompensationRange
                    if (evRange.upper > evRange.lower) {
                        val evIndex = (evRange.lower + progress).coerceIn(evRange.lower, evRange.upper)
                        cameraController.setExposureCompensationIndex(evIndex)
                    }
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserDraggingExposure = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserDraggingExposure = false
            }
        })

        binding.autoExposureButton.setOnClickListener {
            val t = cameraController.telemetry.value
            if (t.supportsManualExposure) {
                cameraController.resetAutoExposureRanging()
            } else {
                cameraController.setExposureCompensationIndex(0)
            }
        }

        binding.previewView.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (v.width > 0 && v.height > 0) {
                cameraController.setViewportSize(v.width, v.height)
            }
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    pipeline.state.collect { state ->
                        renderPipelineState(state)
                    }
                }
                launch {
                    cameraController.telemetry.collect { telemetry ->
                        renderCameraTelemetry(telemetry)
                    }
                }
                launch {
                    pipeline.events.collect { event ->
                        when (event.kind) {
                            ScannerEventKind.CRC_FAILED -> {
                                crcFailures++
                                lastErrorSummary = "${event.title}: ${event.detail}"
                                Log.w("OpticalScanner", "EVENT $lastErrorSummary")
                            }
                            ScannerEventKind.FRAME_FAILED -> {
                                frameFailures++
                                lastErrorSummary = "${event.title}: ${event.detail}"
                                Log.w("OpticalScanner", "EVENT $lastErrorSummary")
                            }
                            ScannerEventKind.TRACKING_LOST -> {
                                lastErrorSummary = "${event.title}: ${event.detail}"
                                Log.i("OpticalScanner", "EVENT $lastErrorSummary")
                            }
                            ScannerEventKind.PACKET_READ_OK -> {
                                lastErrorSummary = ""
                                Log.i("OpticalScanner", "EVENT ${event.title}: ${event.detail}")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun renderPipelineState(state: ReceiverPipelineState) {
        binding.blobOverlay.updateState(
            newRegions = state.regions,
            newSnapshot = state.latestSnapshot,
            newStatus = state.status,
            newBitOrderMode = state.bitOrderMode,
            newActiveDirection = state.activeDirection,
            newCutoutQuad = state.cutoutQuad,
            newTrackingStatus = state.trackingStatus,
            newActiveProfile = state.activeProfile,
            newDebugMode = debugVisible,
        )

        val profileTag = state.activeProfile?.let {
            String.format(Locale.US, "%s (0x%02X)", it.label, it.modeByte)
        } ?: state.discoveryStage.name
        binding.statusTitleText.text = "${state.status.name} • $profileTag"

        renderLiveReadProgress(state)

        if (debugVisible) {
            val d = state.debug
            val errLine = if (lastErrorSummary.isNotEmpty()) "\nlastErr=$lastErrorSummary" else ""
            binding.debugHudText.text = String.format(
                Locale.US,
                "stage=%s track=%s slots=%d angle=%.1f° pitch=%.1fpx agg=%.2f [%.2f..%.2f] " +
                    "bytes=%d/%s crcErr=%d frameErr=%d%s",
                d.discoveryStage.name,
                d.trackingStatus.name,
                d.litSlotCount,
                d.stripAngleDeg,
                d.stripPitchPx,
                d.aggregateBrightness,
                d.discoveryLowLevel,
                d.discoveryHighLevel,
                state.bytesReceivedInBurst,
                state.expectedBytesInBurst?.toString() ?: "?",
                crcFailures,
                frameFailures,
                errLine,
            )
        }

        val packet = state.lastCapturedPacket
        if (packet != null && state.captureSequence != lastCaptureSequenceSeen) {
            lastCaptureSequenceSeen = state.captureSequence
            binding.root.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            renderCapturedPacket(state.captureSequence, state.activeProfile?.displayName, packet)
        }
    }

    private fun renderLiveReadProgress(state: ReceiverPipelineState) {
        val stage = state.discoveryStage
        val profile = state.activeProfile
        val bar = binding.receiveProgressBar

        // Subtle haptic feedback when discovery descriptor locks and payload reception begins.
        if (lastDiscoveryStage != stage) {
            if (stage == DiscoveryStage.PAYLOAD_GUARD ||
                (lastDiscoveryStage == DiscoveryStage.READING_DESCRIPTOR &&
                    (stage == DiscoveryStage.PAYLOAD_MONOCHROME || stage == DiscoveryStage.PAYLOAD_PARALLEL))
            ) {
                binding.root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            lastDiscoveryStage = stage
        }

        val colorPrimary = ContextCompat.getColor(this, R.color.sample_primary)
        val colorWarn = ContextCompat.getColor(this, R.color.sample_accent_warn)
        val colorOk = ContextCompat.getColor(this, R.color.sample_accent_ok)
        val colorErr = ContextCompat.getColor(this, R.color.sample_accent_err)
        val colorText = ContextCompat.getColor(this, R.color.sample_on_surface)
        val colorMuted = ContextCompat.getColor(this, R.color.sample_on_surface_muted)

        when (stage) {
            DiscoveryStage.TRAINING -> {
                binding.receiveProgressLabelText.text = getString(R.string.scanner_progress_training)
                binding.receiveProgressLabelText.setTextColor(colorWarn)
                binding.receiveProgressMetaText.text = "TRAIN"
                setProgressBarIndeterminate(bar, colorWarn)
                binding.liveBytesPreviewText.visibility = View.GONE
            }

            DiscoveryStage.READING_DESCRIPTOR -> {
                binding.receiveProgressLabelText.text = getString(R.string.scanner_progress_descriptor)
                binding.receiveProgressLabelText.setTextColor(colorWarn)
                binding.receiveProgressMetaText.text = "DESC"
                setProgressBarIndeterminate(bar, colorWarn)
                binding.liveBytesPreviewText.visibility = View.GONE
            }

            DiscoveryStage.PAYLOAD_GUARD -> {
                val label = profile?.label ?: "Optical"
                binding.receiveProgressLabelText.text = "$label locked • handover guard…"
                binding.receiveProgressLabelText.setTextColor(colorWarn)
                binding.receiveProgressMetaText.text = "GUARD"
                setProgressBarIndeterminate(bar, colorWarn)
                binding.liveBytesPreviewText.visibility = View.GONE
            }

            DiscoveryStage.PAYLOAD_MONOCHROME,
            DiscoveryStage.PAYLOAD_PARALLEL,
            -> {
                val label = profile?.label ?: stage.label
                val rx = state.bytesReceivedInBurst
                val expected = state.expectedBytesInBurst
                val recentHex = recentHexBytesFor(state)

                if (expected != null && expected > 0) {
                    val clampedRx = rx.coerceIn(0, expected)
                    val pct = (clampedRx * 100) / expected
                    val progress = (clampedRx * 1000) / expected
                    val bps = profile?.nominalBitsPerSecond ?: 16
                    val remainingBytes = (expected - clampedRx + 2).coerceAtLeast(0) // +2 B Fletcher16
                    val etaSec = (remainingBytes * 8f) / bps.toFloat()

                    binding.receiveProgressLabelText.text =
                        String.format(Locale.US, "Reading %s • %d / %d B", label, clampedRx, expected)
                    binding.receiveProgressLabelText.setTextColor(colorPrimary)
                    binding.receiveProgressMetaText.text =
                        String.format(Locale.US, "%d%% • ~%.1fs", pct, etaSec)
                    setProgressBarDeterminate(bar, progress, colorPrimary)
                } else {
                    binding.receiveProgressLabelText.text = if (rx > 0) {
                        "Reading $label • $rx B received…"
                    } else {
                        "Receiving $label • awaiting symbols…"
                    }
                    binding.receiveProgressLabelText.setTextColor(colorPrimary)
                    binding.receiveProgressMetaText.text = if (rx > 0) "$rx B" else "RX"
                    setProgressBarIndeterminate(bar, colorPrimary)
                }

                if (recentHex.isNotEmpty()) {
                    binding.liveBytesPreviewText.visibility = View.VISIBLE
                    binding.liveBytesPreviewText.text = "rx: ${recentHex.joinToString(" ")}"
                } else {
                    binding.liveBytesPreviewText.visibility = View.GONE
                }
            }

            DiscoveryStage.SEEK_DISCOVERY -> {
                binding.liveBytesPreviewText.visibility = View.GONE
                val lastErr = state.lastError
                val captured = state.lastCapturedPacket
                when {
                    state.status == ReceiverStatus.ERROR && !lastErr.isNullOrBlank() -> {
                        binding.receiveProgressLabelText.text = lastErr
                        binding.receiveProgressLabelText.setTextColor(colorErr)
                        binding.receiveProgressMetaText.text = "ERR"
                        setProgressBarDeterminate(bar, 1000, colorErr)
                    }

                    state.status == ReceiverStatus.CAPTURED && captured != null -> {
                        binding.receiveProgressLabelText.text =
                            "Captured #${state.captureSequence} (${captured.payloadBytes.size} B) • ready for next"
                        binding.receiveProgressLabelText.setTextColor(colorOk)
                        binding.receiveProgressMetaText.text = "100%"
                        setProgressBarDeterminate(bar, 1000, colorOk)
                    }

                    state.trackingStatus == TrackingStatus.LOCKED -> {
                        binding.receiveProgressLabelText.text = getString(R.string.scanner_progress_locked_seek)
                        binding.receiveProgressLabelText.setTextColor(colorText)
                        binding.receiveProgressMetaText.text = "LOCKED"
                        setProgressBarDeterminate(bar, 0, colorPrimary)
                    }

                    else -> {
                        binding.receiveProgressLabelText.text = getString(R.string.scanner_progress_seeking)
                        binding.receiveProgressLabelText.setTextColor(colorMuted)
                        binding.receiveProgressMetaText.text = ""
                        setProgressBarDeterminate(bar, 0, colorPrimary)
                    }
                }
            }
        }
    }

    private fun recentHexBytesFor(state: ReceiverPipelineState): List<String> =
        if (state.discoveryStage == DiscoveryStage.PAYLOAD_MONOCHROME) {
            state.debug.monochromeRecentHexBytes
        } else {
            when (state.activeDirection) {
                DetectedBitDirection.REVERSED -> state.debug.reversedLane.recentHexBytes
                DetectedBitDirection.FORWARD -> state.debug.forwardLane.recentHexBytes
                null -> state.debug.forwardLane.recentHexBytes.ifEmpty {
                    state.debug.reversedLane.recentHexBytes
                }
            }
        }

    private fun setProgressBarIndeterminate(
        bar: com.google.android.material.progressindicator.LinearProgressIndicator,
        indicatorColor: Int,
    ) {
        bar.setIndicatorColor(indicatorColor)
        if (!bar.isIndeterminate) {
            bar.visibility = View.INVISIBLE
            bar.isIndeterminate = true
            bar.visibility = View.VISIBLE
        }
    }

    private fun setProgressBarDeterminate(
        bar: com.google.android.material.progressindicator.LinearProgressIndicator,
        progress: Int,
        indicatorColor: Int,
    ) {
        bar.setIndicatorColor(indicatorColor)
        if (bar.isIndeterminate) {
            bar.isIndeterminate = false
        }
        bar.setProgressCompat(progress.coerceIn(0, 1000), true)
    }

    private fun renderCameraTelemetry(t: CameraTelemetry) {
        binding.zoomButton.text = "${t.zoomFactor}x"
        binding.zoomButton.isEnabled = t.availableZoomFactors.size > 1

        val shutterMs = t.currentExposureTimeNs / 1_000_000f
        if (t.supportsManualExposure || !t.isBound) {
            val modeTag = when {
                t.autoExposureRangingActive -> "Auto"
                t.manualExposureActive -> "Manual"
                else -> "AE"
            }
            binding.shutterLabelText.text = String.format(
                Locale.US,
                "Exposure: %s • %.2fms • ISO %d",
                modeTag,
                shutterMs,
                t.currentIso,
            )

            val desiredMax = CameraConfig.EXPOSURE_PRESETS.lastIndex
            if (binding.shutterSeekBar.max != desiredMax) {
                isUpdatingSeekBar = true
                binding.shutterSeekBar.max = desiredMax
                isUpdatingSeekBar = false
            }
            if (!isUserDraggingExposure && t.currentExposureTimeNs > 0L) {
                val nearestIdx = CameraConfig.nearestExposurePresetIndex(
                    exposureTimeNs = t.currentExposureTimeNs,
                    iso = t.currentIso,
                    minIso = t.isoRange.lower,
                )
                if (binding.shutterSeekBar.progress != nearestIdx) {
                    isUpdatingSeekBar = true
                    binding.shutterSeekBar.progress = nearestIdx
                    isUpdatingSeekBar = false
                }
            }
        } else {
            val evRange = t.exposureCompensationRange
            val evSpan = (evRange.upper - evRange.lower).coerceAtLeast(0)
            binding.shutterLabelText.text = String.format(
                Locale.US,
                "Exposure: AE • EV %+d",
                t.currentExposureCompensationIndex,
            )
            binding.shutterSeekBar.isEnabled = evSpan > 0
            if (!isUserDraggingExposure && evSpan > 0) {
                if (binding.shutterSeekBar.max != evSpan) {
                    isUpdatingSeekBar = true
                    binding.shutterSeekBar.max = evSpan
                    isUpdatingSeekBar = false
                }
                val desiredProgress = (t.currentExposureCompensationIndex - evRange.lower)
                    .coerceIn(0, evSpan)
                if (binding.shutterSeekBar.progress != desiredProgress) {
                    isUpdatingSeekBar = true
                    binding.shutterSeekBar.progress = desiredProgress
                    isUpdatingSeekBar = false
                }
            }
        }

        binding.telemetryLineText.text = if (t.errorMessage != null) {
            "Camera error: ${t.errorMessage}"
        } else {
            String.format(
                Locale.US,
                "%.1f fps • %s • ISO %d • %.2f ms%s",
                t.measuredFps,
                t.analysisResolution.ifEmpty { "..." },
                t.currentIso,
                shutterMs,
                if (t.exposureLocked) " • LOCKED" else "",
            )
        }
    }

    private fun renderCapturedPacket(
        sequence: Long,
        profileDisplay: String?,
        packet: CapturedOpticalPacket,
    ) {
        val ts = timeFormat.format(Date(packet.capturedAtEpochMs))
        val linkText = profileDisplay ?: packet.profile.displayName
        val fletcher16 = if (packet.rawFrameBytes.size >= 2) {
            val n = packet.rawFrameBytes.size
            (packet.rawFrameBytes[n - 2].toInt() and 0xFF) or
                ((packet.rawFrameBytes[n - 1].toInt() and 0xFF) shl 8)
        } else {
            0
        }
        binding.packetSummaryHeaderText.text = String.format(
            Locale.US,
            "#%d @ %s • %s • %d B (%d B wire) • F16 0x%04X %s",
            sequence,
            ts,
            linkText,
            packet.payloadBytes.size,
            packet.rawFrameBytes.size,
            fletcher16,
            if (packet.linkCrcValid) "OK" else "FAIL",
        )

        val sb = StringBuilder()
        sb.append(
            String.format(
                Locale.US,
                "profile=%s (0x%02X)",
                packet.profile.label,
                packet.profile.modeByte,
            ),
        )
        packet.direction?.let { dir ->
            sb.append("  dir=").append(dir.name)
        }

        val payload = packet.payloadBytes
        when (val odo = OdometryRecordParser.parse(payload)) {
            is OdometryRecordParser.ParseResult.Valid -> {
                val h = odo.header
                val b = odo.base
                sb.append(
                    String.format(
                        Locale.US,
                        "\n[VersionedRecord v%d size=%d B CRC32=0x%08X OK]",
                        h.version,
                        h.payloadSize,
                        h.checksum.toInt(),
                    ),
                )
                sb.append(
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
                    sb.append("\nutf8: \"").append(String(payload, Charsets.UTF_8)).append('"')
                }
            }
        }
        sb.append("\nhex: ").append(formatHex(payload))

        binding.packetDetailsText.text = sb.toString()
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

    private fun startCamera() {
        if (cameraBound) return
        cameraBound = true
        binding.previewView.post {
            if (binding.previewView.width > 0 && binding.previewView.height > 0) {
                cameraController.setViewportSize(
                    binding.previewView.width,
                    binding.previewView.height,
                )
            }
            lifecycleScope.launch {
                cameraController.bind(
                    context = this@OpticalScannerActivity,
                    lifecycleOwner = this@OpticalScannerActivity,
                    surfaceProvider = binding.previewView.surfaceProvider,
                    config = CameraConfig(),
                )
                pipeline.setArmed(true)
            }
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun formatHex(bytes: ByteArray): String =
        bytes.joinToString(" ") { b -> String.format(Locale.US, "%02X", b.toInt() and 0xFF) }
}
