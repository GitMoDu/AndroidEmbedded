package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleCoroutineScope
import com.dogecoding.android_embedded.R
import com.dogecoding.android_embedded.databinding.FragmentOpticalScannerBinding
import com.dogecoding.android_embedded.inertia.components.smoke_signals.ReceiverStatus
import com.dogecoding.android_embedded.inertia.components.smoke_signals.ScannerEventKind
import com.dogecoding.android_embedded.inertia.components.smoke_signals.ScannerNotificationEvent
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.camera.CameraConfig
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.camera.CameraTelemetry
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.DiscoveryStage
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.ReceiverPipelineState
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BitOrderMode
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.DetectedBitDirection
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.LaneCountMode
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.TrackingStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Renders live scanner HUD telemetry, debug overlay, status/prompt badges, shutter/EV control bar,
 * logical-lane indicator strip, and slide-down notifications for [OpticalScannerFragment].
 */
internal class OpticalScannerHudRenderer(
    private val binding: FragmentOpticalScannerBinding,
    private val lifecycleScope: LifecycleCoroutineScope,
    private val config: OpticalScannerConfig,
) {
    private val slotCells = ArrayList<TextView>(4)
    private var notifDismissJob: Job? = null
    private var destroyed = false

    var isDraggingShutterSlider: Boolean = false

    fun buildBitStripCells(laneCount: Int = 4) {
        if (destroyed) return
        val targetCount = laneCount.coerceIn(1, 8)
        if (slotCells.size == targetCount) return

        val container = binding.layoutBitStrip
        container.removeAllViews()
        slotCells.clear()

        val ctx = binding.root.context
        val density = ctx.resources.displayMetrics.density
        val marginPx = (2 * density).toInt()
        val heightPx = (36 * density).toInt()

        for (slotIndex in 0 until targetCount) {
            val tv = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, heightPx, 1f).apply {
                    marginStart = marginPx
                    marginEnd = marginPx
                }
                gravity = Gravity.CENTER
                text = "$slotIndex"
                textSize = 11f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setBackgroundResource(R.drawable.optical_scanner_bg_bit_cell)
                setTextColor(ContextCompat.getColor(ctx, R.color.optical_scanner_text_secondary))
            }
            container.addView(tv)
            slotCells.add(tv)
        }
    }

    fun render(state: OpticalScannerUiState, captureCardVisible: Boolean) {
        if (destroyed) return
        val ctx = binding.root.context
        renderDebugHud(state)
        renderStatusAndTelemetry(ctx, state)
        renderScanPromptAndStreamProgress(ctx, state, captureCardVisible)
        renderOnScreenShutterBar(ctx, state.camera, state)
        renderLaneIndicatorStrip(ctx, state)
    }

    fun pulseStreamStarted() {
        if (destroyed) return
        val card = binding.cardStreamProgress
        card.animate().cancel()
        card.scaleX = 0.96f
        card.scaleY = 0.96f
        card.alpha = 0.72f
        card.animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(200L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    fun showSlideNotification(event: ScannerNotificationEvent) {
        if (destroyed) return
        val ctx = binding.root.context

        val (accentColorRes, bgHex, holdMs) = when (event.kind) {
            ScannerEventKind.PACKET_READ_OK -> Triple(R.color.optical_scanner_accent_green, 0xEE0D2218.toInt(), 3600L)
            ScannerEventKind.CRC_FAILED -> Triple(R.color.optical_scanner_accent_coral, 0xEE260E12.toInt(), 3400L)
            ScannerEventKind.FRAME_FAILED -> Triple(R.color.optical_scanner_accent_coral, 0xEE260E12.toInt(), 3000L)
            ScannerEventKind.TRACKING_LOST -> Triple(R.color.optical_scanner_accent_amber, 0xEE261C0A.toInt(), 2600L)
        }
        val accentColor = ContextCompat.getColor(ctx, accentColorRes)

        binding.cardSlideNotification.strokeColor = accentColor
        binding.cardSlideNotification.setCardBackgroundColor(bgHex)
        binding.viewNotifAccent.setBackgroundColor(accentColor)
        binding.tvNotifTitle.setTextColor(accentColor)
        binding.tvNotifTitle.text = event.title
        binding.tvNotifDetail.text = event.detail

        if (event.kind == ScannerEventKind.CRC_FAILED && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            binding.root.performHapticFeedback(HapticFeedbackConstants.REJECT)
        }

        val slideOffsetPx = -72f * ctx.resources.displayMetrics.density
        binding.cardSlideNotification.animate().cancel()
        binding.cardSlideNotification.visibility = View.VISIBLE
        binding.cardSlideNotification.translationY = slideOffsetPx
        binding.cardSlideNotification.alpha = 0f
        binding.cardSlideNotification.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(240L)
            .setInterpolator(DecelerateInterpolator())
            .start()

        notifDismissJob?.cancel()
        notifDismissJob = lifecycleScope.launch {
            delay(holdMs)
            if (destroyed) return@launch
            binding.cardSlideNotification.animate()
                .translationY(slideOffsetPx * 0.8f)
                .alpha(0f)
                .setDuration(220L)
                .withEndAction {
                    if (!destroyed) {
                        binding.cardSlideNotification.visibility = View.GONE
                    }
                }
                .start()
        }
    }

    fun destroy() {
        destroyed = true
        notifDismissJob?.cancel()
        notifDismissJob = null
        binding.cardSlideNotification.animate().cancel()
        binding.cardStreamProgress.animate().cancel()
        slotCells.clear()
    }

    private fun renderDebugHud(state: OpticalScannerUiState) {
        val pipeline = state.pipeline
        val camera = state.camera

        binding.cardDebugHud.visibility = if (state.debugMode) View.VISIBLE else View.GONE
        if (!state.debugMode) return

        val dbg = pipeline.debug
        val fpsRangeStr = camera.appliedFpsRange?.let { "${it.lower}..${it.upper}" } ?: "auto"
        binding.tvDebugHeader.text = String.format(
            Locale.US,
            "DBG • %.1ffps (%s) %dx dt=%.1fms rot=%d° • %s→%s",
            camera.measuredFps,
            fpsRangeStr,
            camera.zoomFactor,
            dbg.frameDtMs,
            dbg.rotationDegrees,
            dbg.viewportResolution,
            dbg.uprightFrameResolution,
        )
        val adapt = dbg.adaptive
        val trackDesc = if (dbg.trackingStatus == TrackingStatus.LOCKED) {
            String.format(
                Locale.US,
                "LOCK %.0f° p=%.0f c=%+.2f",
                dbg.stripAngleDeg,
                dbg.stripPitchPx,
                dbg.perspectiveC,
            )
        } else {
            dbg.trackingStatus.label
        }
        val adaptDesc = String.format(
            Locale.US,
            "AUTO(%s %d..%d t=%d)",
            if (adapt.calibrated) "CAL" else "EST",
            (adapt.globalOff * 255f).toInt(),
            (adapt.globalOn * 255f).toInt(),
            (adapt.effectiveThreshold * 255f).toInt(),
        )
        val expHud = if (camera.manualExposureActive) {
            String.format(
                Locale.US,
                "MAN:%.2fms ISO%d",
                camera.currentExposureTimeNs / 1_000_000.0,
                camera.currentIso,
            )
        } else {
            String.format(
                Locale.US,
                "AE:%s EV:%d",
                if (camera.exposureLocked) "LOCK" else "AUTO",
                camera.currentExposureCompensationIndex,
            )
        }
        binding.tvDebugTrackAdapt.text = String.format(
            Locale.US,
            "DSC:%s(%d) | TRK:%s[%s] | %s | %s",
            dbg.discoveryStage.label,
            (dbg.aggregateBrightness * 255f).toInt(),
            trackDesc,
            state.laneCountMode.shortLabel,
            adaptDesc,
            expHud,
        )
        val laneTag = dbg.activeProfile?.label ?: "${pipeline.regions.size}pts"
        binding.tvDebugLiveBytes.text = String.format(
            Locale.US,
            "LIVE  lanes=0x%X | %s grps=%d bit=%d/5 | lit=%d",
            dbg.liveLaneMask,
            laneTag,
            dbg.parallelGroupsDecoded,
            dbg.parallelGroupBitCount,
            dbg.litSlotCount,
        )
        if (dbg.activeProfile?.isMonochrome == true ||
            (dbg.activeProfile?.isRgb != true && dbg.monochromeRecentHexBytes.isNotEmpty())
        ) {
            val monoTail = dbg.monochromeRecentHexBytes.takeLast(14).joinToString(" ").ifEmpty { "-" }
            binding.tvDebugFwdStream.text =
                "1-LANE [${dbg.discoveryStage.label} ${dbg.monochromeBytesReceived}/${dbg.monochromeExpectedBytes ?: "?"}]: $monoTail"
            val fwdTail = dbg.forwardLane.recentHexBytes.takeLast(10).joinToString(" ").ifEmpty { "-" }
            binding.tvDebugRevStream.text =
                "PAR  grps=${dbg.parallelGroupsDecoded} | $fwdTail"
        } else {
            val fwdTail = dbg.forwardLane.recentHexBytes.takeLast(14).joinToString(" ").ifEmpty { "-" }
            val revTail = dbg.reversedLane.recentHexBytes.takeLast(14).joinToString(" ").ifEmpty { "-" }
            binding.tvDebugFwdStream.text = buildString {
                append("FWD [${dbg.forwardLane.status.name} g${dbg.forwardLane.groupsDecoded}]: $fwdTail")
                dbg.forwardLane.lastError?.let { append(" ($it)") }
            }
            binding.tvDebugRevStream.text = buildString {
                append("REV [${dbg.reversedLane.status.name} g${dbg.reversedLane.groupsDecoded}]: $revTail")
                dbg.reversedLane.lastError?.let { append(" ($it)") }
            }
        }
    }

    private fun renderStatusAndTelemetry(ctx: Context, state: OpticalScannerUiState) {
        val pipeline = state.pipeline
        val camera = state.camera

        val (statusLabel, statusColorRes) = when {
            camera.unsupportedFps -> "LOW FPS" to R.color.optical_scanner_accent_coral
            pipeline.status == ReceiverStatus.DISARMED -> "PAUSED" to R.color.optical_scanner_text_muted
            pipeline.status == ReceiverStatus.ERROR -> "RETRY" to R.color.optical_scanner_accent_coral
            pipeline.discoveryStage == DiscoveryStage.TRAINING -> "SYNC" to R.color.optical_scanner_accent_amber
            pipeline.discoveryStage == DiscoveryStage.READING_DESCRIPTOR -> "PROFILE" to R.color.optical_scanner_accent_amber
            pipeline.discoveryStage == DiscoveryStage.PAYLOAD_GUARD -> "STREAM" to R.color.optical_scanner_accent_green
            pipeline.discoveryStage == DiscoveryStage.PAYLOAD_MONOCHROME ||
                pipeline.discoveryStage == DiscoveryStage.PAYLOAD_PARALLEL -> {
                val tag = pipeline.activeProfile?.label?.let { "RX $it" } ?: "RX"
                tag to R.color.optical_scanner_accent_green
            }
            pipeline.status == ReceiverStatus.CAPTURED -> "SCANNING" to R.color.optical_scanner_accent_green
            else -> "SCANNING" to R.color.optical_scanner_accent_cyan
        }
        if (binding.tvStatusBadge.text != statusLabel) {
            binding.tvStatusBadge.text = statusLabel
        }
        val statusColor = ContextCompat.getColor(ctx, statusColorRes)
        if (binding.tvStatusBadge.currentTextColor != statusColor) {
            binding.tvStatusBadge.setTextColor(statusColor)
        }

        val topStrokeColorRes = when {
            pipeline.status == ReceiverStatus.DISARMED -> R.color.optical_scanner_stroke_subtle
            pipeline.isValidStreamActive -> R.color.optical_scanner_accent_green
            pipeline.discoveryStage == DiscoveryStage.TRAINING ||
                pipeline.discoveryStage == DiscoveryStage.READING_DESCRIPTOR -> R.color.optical_scanner_accent_amber
            else -> R.color.optical_scanner_stroke_subtle
        }
        val topStrokeColor = ContextCompat.getColor(ctx, topStrokeColorRes)
        if (binding.cardTopHud.strokeColorStateList?.defaultColor != topStrokeColor) {
            binding.cardTopHud.setStrokeColor(ColorStateList.valueOf(topStrokeColor))
        }

        val fpsText = String.format(Locale.US, "%.1f fps", camera.measuredFps)
        val telemetryText = buildString {
            append("$fpsText (${camera.analysisResolution})")
            if (camera.manualExposureActive && camera.currentExposureTimeNs > 0L) {
                append(String.format(Locale.US, " • %.2fms", camera.currentExposureTimeNs / 1_000_000.0))
            }
            if (state.laneCountMode != LaneCountMode.AUTO) {
                append(" • ${state.laneCountMode.shortLabel}")
            }
            pipeline.activeProfile?.let { profile ->
                append(" • ${profile.label}")
            } ?: append(" • ${pipeline.discoveryStage.label}")
            pipeline.activeDirection?.let { dir ->
                append(" • ${dir.label}")
            }
            if (pipeline.isValidStreamActive) {
                val expected = pipeline.expectedBytesInBurst
                if (expected != null && expected > 0) {
                    append(" • ${pipeline.bytesReceivedInBurst}/$expected B")
                } else if (pipeline.symbolsReceivedInBurst > 0) {
                    val isMono = pipeline.discoveryStage == DiscoveryStage.PAYLOAD_MONOCHROME
                    val byteText = formatByteProgress(pipeline.bytesReceivedInBurst, pipeline.symbolsReceivedInBurst, isMono)
                    append(" • $byteText B")
                }
            }
        }
        if (binding.tvTelemetryLine.text != telemetryText) {
            binding.tvTelemetryLine.text = telemetryText
        }

        // Stream progress is rendered in the dedicated live card below the top HUD.
        if (binding.progressBurst.visibility != View.GONE) {
            binding.progressBurst.visibility = View.GONE
        }
    }

    private fun renderScanPromptAndStreamProgress(
        ctx: Context,
        state: OpticalScannerUiState,
        captureCardVisible: Boolean,
    ) {
        val pipeline = state.pipeline
        val showStreamCard = pipeline.status != ReceiverStatus.DISARMED &&
            pipeline.discoveryStage != DiscoveryStage.SEEK_DISCOVERY

        if (showStreamCard) {
            if (binding.tvScanPrompt.visibility != View.GONE) {
                binding.tvScanPrompt.visibility = View.GONE
            }
            if (binding.cardStreamProgress.visibility != View.VISIBLE) {
                binding.cardStreamProgress.visibility = View.VISIBLE
            }
            renderStreamProgressCard(ctx, pipeline)
            return
        }

        if (binding.cardStreamProgress.visibility != View.GONE) {
            binding.cardStreamProgress.visibility = View.GONE
        }

        val (promptVisible, promptText, promptColorRes) = when (pipeline.status) {
            ReceiverStatus.ARMED,
            ReceiverStatus.CAPTURED,
            -> Triple(
                true,
                when {
                    captureCardVisible && pipeline.trackingStatus == TrackingStatus.LOCKED ->
                        "Strip locked — scanning for next read"
                    captureCardVisible ->
                        "Scanning — point at next ${config.targetLabelShort} to read"
                    pipeline.trackingStatus == TrackingStatus.LOCKED && pipeline.activeProfile == null ->
                        "LEDs locked — waiting for stream..."
                    pipeline.trackingStatus == TrackingStatus.LOCKED ->
                        "${pipeline.activeProfile?.label ?: "Strip"} locked — waiting for stream"
                    pipeline.trackingStatus == TrackingStatus.SEARCHING -> {
                        val modeSuffix = if (state.laneCountMode != LaneCountMode.AUTO) {
                            " (${state.laneCountMode.displayName})"
                        } else {
                            ""
                        }
                        "Point at ${config.targetLabel}$modeSuffix — scanning automatically"
                    }
                    else ->
                        "Scanning (${state.bitOrderMode.displayName}) — waiting for signal"
                },
                if (pipeline.trackingStatus == TrackingStatus.LOCKED) {
                    R.color.optical_scanner_accent_cyan
                } else {
                    R.color.optical_scanner_text_primary
                },
            )
            ReceiverStatus.SIGNAL_DETECTED,
            ReceiverStatus.RECEIVING,
            -> Triple(
                true,
                "Optical signal detected — syncing...",
                R.color.optical_scanner_accent_amber,
            )
            ReceiverStatus.ERROR -> Triple(
                true,
                pipeline.lastError ?: "Packet interrupted — listening for retry",
                R.color.optical_scanner_accent_coral,
            )
            ReceiverStatus.DISARMED -> Triple(false, "", R.color.optical_scanner_text_primary)
        }
        val promptVis = if (promptVisible) View.VISIBLE else View.GONE
        if (binding.tvScanPrompt.visibility != promptVis) {
            binding.tvScanPrompt.visibility = promptVis
        }
        if (promptVisible) {
            if (binding.tvScanPrompt.text != promptText) {
                binding.tvScanPrompt.text = promptText
            }
            val promptColor = ContextCompat.getColor(ctx, promptColorRes)
            if (binding.tvScanPrompt.currentTextColor != promptColor) {
                binding.tvScanPrompt.setTextColor(promptColor)
            }
        }
    }

    private fun renderStreamProgressCard(
        ctx: Context,
        pipeline: ReceiverPipelineState,
    ) {
        val stage = pipeline.discoveryStage
        val validStream = pipeline.isValidStreamActive
        val greenColor = ContextCompat.getColor(ctx, R.color.optical_scanner_accent_green)
        val amberColor = ContextCompat.getColor(ctx, R.color.optical_scanner_accent_amber)
        val mutedColor = ContextCompat.getColor(ctx, R.color.optical_scanner_text_muted)

        val accentColor = if (validStream) greenColor else amberColor
        val cardBg = if (validStream) 0xE80A2016.toInt() else 0xE61C160B.toInt()

        if (binding.cardStreamProgress.strokeColorStateList?.defaultColor != accentColor) {
            binding.cardStreamProgress.setStrokeColor(ColorStateList.valueOf(accentColor))
        }
        binding.cardStreamProgress.setCardBackgroundColor(cardBg)
        binding.viewStreamDot.backgroundTintList = ColorStateList.valueOf(accentColor)
        binding.viewStreamDot.alpha = when (stage) {
            DiscoveryStage.PAYLOAD_MONOCHROME,
            DiscoveryStage.PAYLOAD_PARALLEL,
            -> if (pipeline.symbolCellProgress % 2 == 0) 1.0f else 0.42f
            else -> 1.0f
        }

        val profileName = pipeline.activeProfile?.displayName ?: pipeline.activeProfile?.label ?: "Optical"
        val dirSuffix = pipeline.activeDirection?.let { " · ${it.label}" } ?: ""
        val titleText = when (stage) {
            DiscoveryStage.TRAINING -> "Syncing Discovery..."
            DiscoveryStage.READING_DESCRIPTOR -> "Validating Profile..."
            DiscoveryStage.PAYLOAD_GUARD -> "STREAM STARTED · $profileName"
            DiscoveryStage.PAYLOAD_MONOCHROME,
            DiscoveryStage.PAYLOAD_PARALLEL,
            -> "RECEIVING · $profileName$dirSuffix"
            DiscoveryStage.SEEK_DISCOVERY -> ""
        }
        if (binding.tvStreamTitle.text != titleText) {
            binding.tvStreamTitle.text = titleText
        }
        if (binding.tvStreamTitle.currentTextColor != accentColor) {
            binding.tvStreamTitle.setTextColor(accentColor)
        }

        val isMono = stage == DiscoveryStage.PAYLOAD_MONOCHROME
        val elapsedSec = pipeline.streamElapsedMs / 1000.0
        val elapsedStr = String.format(Locale.US, "%.1fs", elapsedSec)
        val expected = pipeline.expectedBytesInBurst
        val metricsText = when (stage) {
            DiscoveryStage.TRAINING -> "SYNC"
            DiscoveryStage.READING_DESCRIPTOR ->
                "${pipeline.symbolCellProgress.coerceIn(0, 5)}/5 bits"
            DiscoveryStage.PAYLOAD_GUARD ->
                "${(pipeline.discoveryStepProgress.coerceIn(0f, 1f) * 100f).toInt()}%"
            DiscoveryStage.PAYLOAD_MONOCHROME,
            DiscoveryStage.PAYLOAD_PARALLEL,
            -> {
                if (expected != null && expected > 0) {
                    "${pipeline.bytesReceivedInBurst}/$expected B • $elapsedStr"
                } else {
                    val byteStr = formatByteProgress(
                        bytes = pipeline.bytesReceivedInBurst,
                        symbols = pipeline.symbolsReceivedInBurst,
                        showHalfByte = isMono,
                    )
                    "$byteStr B • $elapsedStr"
                }
            }
            DiscoveryStage.SEEK_DISCOVERY -> ""
        }
        if (binding.tvStreamMetrics.text != metricsText) {
            binding.tvStreamMetrics.text = metricsText
        }

        val detailText = when (stage) {
            DiscoveryStage.TRAINING -> "Hold steady"
            DiscoveryStage.READING_DESCRIPTOR -> "Checking header"
            DiscoveryStage.PAYLOAD_GUARD -> "Handover • hold steady"
            DiscoveryStage.PAYLOAD_MONOCHROME,
            DiscoveryStage.PAYLOAD_PARALLEL,
            -> {
                val syms = pipeline.symbolsReceivedInBurst
                val cell = pipeline.symbolCellProgress.coerceIn(0, 5)
                if (pipeline.streamElapsedMs >= 750L && pipeline.bytesReceivedInBurst > 0) {
                    val rate = pipeline.bytesReceivedInBurst * 1000.0 / pipeline.streamElapsedMs.toDouble()
                    String.format(Locale.US, "%d sym · %.1f B/s", syms, rate)
                } else {
                    "$syms sym · bit $cell/5"
                }
            }
            DiscoveryStage.SEEK_DISCOVERY -> ""
        }
        if (binding.tvStreamDetail.text != detailText) {
            binding.tvStreamDetail.text = detailText
        }

        // 4-step pipeline indicator: SYNC -> PROFILE -> LOCK -> DATA
        val activeStepIndex = when (stage) {
            DiscoveryStage.TRAINING -> 0
            DiscoveryStage.READING_DESCRIPTOR -> 1
            DiscoveryStage.PAYLOAD_GUARD -> 2
            DiscoveryStage.PAYLOAD_MONOCHROME,
            DiscoveryStage.PAYLOAD_PARALLEL,
            -> 3
            DiscoveryStage.SEEK_DISCOVERY -> -1
        }
        styleStageStep(binding.tvStageSync, stepIndex = 0, activeIndex = activeStepIndex, accentColor, greenColor, mutedColor)
        styleStageStep(binding.tvStageProfile, stepIndex = 1, activeIndex = activeStepIndex, accentColor, greenColor, mutedColor)
        styleStageStep(binding.tvStageLock, stepIndex = 2, activeIndex = activeStepIndex, accentColor, greenColor, mutedColor)
        styleStageStep(binding.tvStageData, stepIndex = 3, activeIndex = activeStepIndex, accentColor, greenColor, mutedColor)

        val tintList = ColorStateList.valueOf(accentColor)
        binding.progressStream.progressTintList = tintList
        binding.progressStream.indeterminateTintList = tintList

        when (stage) {
            DiscoveryStage.TRAINING -> {
                if (binding.progressStream.isIndeterminate) {
                    binding.progressStream.isIndeterminate = false
                }
                binding.progressStream.max = 100
                binding.progressStream.progress = (12 + (pipeline.discoveryStepProgress.coerceIn(0f, 1f) * 18f).toInt())
                    .coerceIn(12, 30)
            }
            DiscoveryStage.READING_DESCRIPTOR -> {
                if (binding.progressStream.isIndeterminate) {
                    binding.progressStream.isIndeterminate = false
                }
                binding.progressStream.max = 100
                binding.progressStream.progress = (30 + (pipeline.discoveryStepProgress.coerceIn(0f, 1f) * 40f).toInt())
                    .coerceIn(30, 70)
            }
            DiscoveryStage.PAYLOAD_GUARD -> {
                if (binding.progressStream.isIndeterminate) {
                    binding.progressStream.isIndeterminate = false
                }
                binding.progressStream.max = 100
                binding.progressStream.progress = (70 + (pipeline.discoveryStepProgress.coerceIn(0f, 1f) * 30f).toInt())
                    .coerceIn(70, 100)
            }
            DiscoveryStage.PAYLOAD_MONOCHROME,
            DiscoveryStage.PAYLOAD_PARALLEL,
            -> {
                if (expected != null && expected > 0) {
                    if (binding.progressStream.isIndeterminate) {
                        binding.progressStream.isIndeterminate = false
                    }
                    binding.progressStream.max = expected
                    binding.progressStream.progress = pipeline.bytesReceivedInBurst.coerceIn(0, expected)
                } else {
                    if (!binding.progressStream.isIndeterminate) {
                        binding.progressStream.isIndeterminate = true
                    }
                }
            }
            DiscoveryStage.SEEK_DISCOVERY -> Unit
        }
    }

    private fun styleStageStep(
        view: TextView,
        stepIndex: Int,
        activeIndex: Int,
        accentColor: Int,
        doneColor: Int,
        mutedColor: Int,
    ) {
        val targetColor = when {
            stepIndex < activeIndex -> doneColor
            stepIndex == activeIndex -> accentColor
            else -> mutedColor
        }
        if (view.currentTextColor != targetColor) {
            view.setTextColor(targetColor)
        }
        view.alpha = when {
            stepIndex == activeIndex -> 1.0f
            stepIndex < activeIndex -> 0.85f
            else -> 0.45f
        }
    }

    private fun formatByteProgress(bytes: Int, symbols: Int, showHalfByte: Boolean): String =
        if (showHalfByte && symbols % 2 == 1) "$bytes.5" else "$bytes"

    private fun renderOnScreenShutterBar(
        ctx: Context,
        camera: CameraTelemetry,
        state: OpticalScannerUiState,
    ) {
        if (camera.manualExposureActive) {
            if (binding.cardShutterBar.visibility != View.VISIBLE) {
                binding.cardShutterBar.visibility = View.VISIBLE
            }
            val ms = camera.currentExposureTimeNs / 1_000_000.0
            val shutterText = if (ms >= 10.0) {
                String.format(Locale.US, "%.1fms", ms)
            } else {
                String.format(Locale.US, "%.2fms", ms)
            }
            if (binding.tvShutterValue.text != shutterText) {
                binding.tvShutterValue.text = shutterText
            }
            val isoText = "ISO ${camera.currentIso}"
            if (binding.tvShutterIso.text != isoText) {
                binding.tvShutterIso.text = isoText
            }
            if (binding.tvShutterIso.visibility != View.VISIBLE) {
                binding.tvShutterIso.visibility = View.VISIBLE
            }

            if (binding.btnShutterAuto.visibility != View.VISIBLE) {
                binding.btnShutterAuto.visibility = View.VISIBLE
            }
            val autoActive = camera.autoExposureRangingActive
            binding.btnShutterAuto.setBackgroundResource(
                if (autoActive) R.drawable.optical_scanner_bg_zoom_indicator else R.drawable.optical_scanner_bg_pill_chip,
            )
            binding.btnShutterAuto.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (autoActive) R.color.optical_scanner_accent_cyan_on else R.color.optical_scanner_text_secondary,
                ),
            )

            val maxIdx = CameraConfig.EXPOSURE_PRESETS.lastIndex.toFloat()
            if (!binding.sliderExposure.isEnabled) {
                binding.sliderExposure.isEnabled = true
            }
            if (!isDraggingShutterSlider) {
                if (binding.sliderExposure.valueFrom != 0f || binding.sliderExposure.valueTo != maxIdx) {
                    binding.sliderExposure.value = 0f.coerceIn(binding.sliderExposure.valueFrom, binding.sliderExposure.valueTo)
                    binding.sliderExposure.valueFrom = 0f
                    binding.sliderExposure.valueTo = maxIdx
                }
                val presetVal = state.exposurePresetIndex.toFloat().coerceIn(0f, maxIdx)
                if (binding.sliderExposure.value != presetVal) {
                    binding.sliderExposure.value = presetVal
                }
            }
        } else {
            val evRange = camera.exposureCompensationRange
            val evSupported = evRange.upper > evRange.lower
            val barVis = if (evSupported) View.VISIBLE else View.GONE
            if (binding.cardShutterBar.visibility != barVis) {
                binding.cardShutterBar.visibility = barVis
            }
            if (!evSupported) return

            val evText = "EV ${camera.currentExposureCompensationIndex}"
            if (binding.tvShutterValue.text != evText) {
                binding.tvShutterValue.text = evText
            }
            if (binding.tvShutterIso.text != "AE") {
                binding.tvShutterIso.text = "AE"
            }
            if (binding.tvShutterIso.visibility != View.VISIBLE) {
                binding.tvShutterIso.visibility = View.VISIBLE
            }
            if (binding.btnShutterAuto.visibility != View.GONE) {
                binding.btnShutterAuto.visibility = View.GONE
            }
            if (!binding.sliderExposure.isEnabled) {
                binding.sliderExposure.isEnabled = true
            }
            if (!isDraggingShutterSlider) {
                if (binding.sliderExposure.valueFrom != evRange.lower.toFloat() ||
                    binding.sliderExposure.valueTo != evRange.upper.toFloat()
                ) {
                    binding.sliderExposure.value = evRange.lower.toFloat()
                        .coerceIn(binding.sliderExposure.valueFrom, binding.sliderExposure.valueTo)
                    binding.sliderExposure.valueFrom = evRange.lower.toFloat()
                    binding.sliderExposure.valueTo = evRange.upper.toFloat()
                }
                val evVal = camera.currentExposureCompensationIndex.toFloat()
                    .coerceIn(binding.sliderExposure.valueFrom, binding.sliderExposure.valueTo)
                if (binding.sliderExposure.value != evVal) {
                    binding.sliderExposure.value = evVal
                }
            }
        }
    }

    private fun renderLaneIndicatorStrip(ctx: Context, state: OpticalScannerUiState) {
        val pipeline = state.pipeline
        val snapshot = pipeline.latestSnapshot
        val validatedProfile = pipeline.activeProfile
        if (validatedProfile == null) {
            buildBitStripCells(1)
            val cell = slotCells.firstOrNull() ?: return
            val dbg = pipeline.debug
            val discContrast = dbg.discoveryHighLevel - dbg.discoveryLowLevel
            val discMid = (dbg.discoveryLowLevel + dbg.discoveryHighLevel) * 0.5f
            val isHigh = (discContrast >= 0.08f && dbg.aggregateBrightness >= discMid) ||
                (snapshot?.channels?.any { it.isHigh } == true)
            cell.text = when (pipeline.discoveryStage) {
                DiscoveryStage.TRAINING -> "TRAIN"
                DiscoveryStage.READING_DESCRIPTOR -> "DESC"
                else -> "DSC"
            }
            if (isHigh) {
                cell.setBackgroundColor(ContextCompat.getColor(ctx, R.color.optical_scanner_accent_green))
                cell.setTextColor(ContextCompat.getColor(ctx, R.color.optical_scanner_accent_cyan_on))
            } else {
                cell.setBackgroundResource(R.drawable.optical_scanner_bg_bit_cell)
                cell.setTextColor(ContextCompat.getColor(ctx, R.color.optical_scanner_text_secondary))
            }
            return
        }

        val logicalLaneCount = validatedProfile.laneCount
        val displayedCells = logicalLaneCount.coerceIn(1, 8)
        buildBitStripCells(displayedCells)

        val effectiveDir = pipeline.activeDirection ?: when (state.bitOrderMode) {
            BitOrderMode.FORWARD -> DetectedBitDirection.FORWARD
            BitOrderMode.REVERSED -> DetectedBitDirection.REVERSED
            BitOrderMode.AUTO -> null
        }
        val channels = snapshot?.channels.orEmpty()
        val lastCell = slotCells.lastIndex
        slotCells.forEachIndexed { cellIdx, cell ->
            val isHigh = if (channels.isNotEmpty()) {
                val start = (cellIdx * channels.size) / displayedCells
                val end = (((cellIdx + 1) * channels.size) / displayedCells).coerceAtLeast(start + 1)
                    .coerceAtMost(channels.size)
                var highCount = 0
                for (s in start until end) {
                    if (channels[s].isHigh) highCount++
                }
                highCount * 2 >= (end - start)
            } else {
                false
            }
            cell.text = when {
                logicalLaneCount > displayedCells -> "${cellIdx * (logicalLaneCount / displayedCells)}"
                logicalLaneCount == 1 -> if (validatedProfile.isRgb) "RGB" else "1L"
                effectiveDir == DetectedBitDirection.FORWARD -> "L$cellIdx"
                effectiveDir == DetectedBitDirection.REVERSED -> "L${lastCell - cellIdx}"
                else -> "L$cellIdx"
            }
            if (isHigh) {
                cell.setBackgroundColor(ContextCompat.getColor(ctx, R.color.optical_scanner_accent_green))
                cell.setTextColor(ContextCompat.getColor(ctx, R.color.optical_scanner_accent_cyan_on))
            } else {
                cell.setBackgroundResource(R.drawable.optical_scanner_bg_bit_cell)
                cell.setTextColor(ContextCompat.getColor(ctx, R.color.optical_scanner_text_secondary))
            }
        }
    }
}
