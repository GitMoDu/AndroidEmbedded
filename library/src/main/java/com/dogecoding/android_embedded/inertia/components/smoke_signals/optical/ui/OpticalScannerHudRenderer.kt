package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.ui

import android.content.Context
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
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BitOrderMode
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.DetectedBitDirection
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
        renderScanPrompt(ctx, state, captureCardVisible)
        renderOnScreenShutterBar(ctx, state.camera, state)
        renderLaneIndicatorStrip(ctx, state)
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
            "DSC:%s(%d) | TRK:%s | %s | %s",
            dbg.discoveryStage.label,
            (dbg.aggregateBrightness * 255f).toInt(),
            trackDesc,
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

        val (statusLabel, statusColorRes) = when (pipeline.status) {
            ReceiverStatus.ARMED -> "SCANNING" to R.color.optical_scanner_accent_cyan
            ReceiverStatus.SIGNAL_DETECTED -> when (pipeline.discoveryStage) {
                DiscoveryStage.TRAINING -> "TRAIN" to R.color.optical_scanner_accent_amber
                DiscoveryStage.READING_DESCRIPTOR -> "DESC" to R.color.optical_scanner_accent_amber
                DiscoveryStage.PAYLOAD_GUARD -> "GUARD" to R.color.optical_scanner_accent_amber
                else -> "LOCK" to R.color.optical_scanner_accent_amber
            }
            ReceiverStatus.RECEIVING -> (pipeline.activeProfile?.label ?: "RX") to R.color.optical_scanner_accent_amber
            ReceiverStatus.CAPTURED -> "SCANNING" to R.color.optical_scanner_accent_green
            ReceiverStatus.DISARMED -> "PAUSED" to R.color.optical_scanner_text_muted
            ReceiverStatus.ERROR -> "RETRY" to R.color.optical_scanner_accent_coral
        }
        if (binding.tvStatusBadge.text != statusLabel) {
            binding.tvStatusBadge.text = statusLabel
        }
        val statusColor = ContextCompat.getColor(ctx, statusColorRes)
        if (binding.tvStatusBadge.currentTextColor != statusColor) {
            binding.tvStatusBadge.setTextColor(statusColor)
        }

        val fpsText = String.format(Locale.US, "%.1f fps", camera.measuredFps)
        val telemetryText = buildString {
            append("$fpsText (${camera.analysisResolution})")
            if (camera.manualExposureActive && camera.currentExposureTimeNs > 0L) {
                append(String.format(Locale.US, " • %.2fms", camera.currentExposureTimeNs / 1_000_000.0))
            }
            pipeline.activeProfile?.let { profile ->
                append(" • ${profile.label}")
            } ?: append(" • ${pipeline.discoveryStage.label}")
            pipeline.activeDirection?.let { dir ->
                append(" • ${dir.label}")
            }
            if (pipeline.status == ReceiverStatus.RECEIVING) {
                val expected = pipeline.expectedBytesInBurst
                if (expected != null && expected > 0) {
                    append(" • ${pipeline.bytesReceivedInBurst}/$expected B")
                } else {
                    append(" • ${pipeline.bytesReceivedInBurst} B")
                }
            }
        }
        if (binding.tvTelemetryLine.text != telemetryText) {
            binding.tvTelemetryLine.text = telemetryText
        }

        when (pipeline.status) {
            ReceiverStatus.SIGNAL_DETECTED -> {
                binding.progressBurst.visibility = View.VISIBLE
                binding.progressBurst.isIndeterminate = true
            }
            ReceiverStatus.RECEIVING -> {
                binding.progressBurst.visibility = View.VISIBLE
                val expected = pipeline.expectedBytesInBurst
                if (expected != null && expected > 0) {
                    binding.progressBurst.isIndeterminate = false
                    binding.progressBurst.max = expected
                    binding.progressBurst.progress = pipeline.bytesReceivedInBurst.coerceIn(0, expected)
                } else {
                    binding.progressBurst.isIndeterminate = true
                }
            }
            else -> {
                binding.progressBurst.visibility = View.GONE
            }
        }
    }

    private fun renderScanPrompt(
        ctx: Context,
        state: OpticalScannerUiState,
        captureCardVisible: Boolean,
    ) {
        val pipeline = state.pipeline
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
                        "LEDs detected — waiting for discovery..."
                    pipeline.trackingStatus == TrackingStatus.LOCKED ->
                        "${pipeline.activeProfile?.label ?: "Strip"} locked — listening for signal"
                    pipeline.trackingStatus == TrackingStatus.SEARCHING ->
                        "Point at ${config.targetLabel} — scanning automatically"
                    else ->
                        "Scanning (${state.bitOrderMode.displayName}) — waiting for signal"
                },
                if (pipeline.trackingStatus == TrackingStatus.LOCKED) {
                    R.color.optical_scanner_accent_green
                } else {
                    R.color.optical_scanner_text_primary
                },
            )
            ReceiverStatus.SIGNAL_DETECTED -> Triple(
                true,
                when (pipeline.discoveryStage) {
                    DiscoveryStage.TRAINING -> "Discovery sync — locking version..."
                    DiscoveryStage.READING_DESCRIPTOR -> "Reading discovery profile..."
                    DiscoveryStage.PAYLOAD_GUARD -> {
                        val profileName = pipeline.activeProfile?.displayName ?: "payload"
                        "Discovery OK ($profileName) — 100 ms handover..."
                    }
                    DiscoveryStage.PAYLOAD_MONOCHROME -> "Receiving 1-lane 4B/5B payload..."
                    DiscoveryStage.PAYLOAD_PARALLEL -> {
                        val profileName = pipeline.activeProfile?.label ?: "multi-lane"
                        "Receiving $profileName 4B/5B payload..."
                    }
                    DiscoveryStage.SEEK_DISCOVERY -> "Optical signal detected — locking discovery..."
                },
                R.color.optical_scanner_accent_amber,
            )
            ReceiverStatus.RECEIVING -> {
                val expected = pipeline.expectedBytesInBurst
                val modePrefix = pipeline.activeProfile?.let { "${it.label} 4B/5B" } ?: "Optical"
                Triple(
                    true,
                    if (expected != null && expected > 0) {
                        "$modePrefix — receiving ${pipeline.bytesReceivedInBurst}/$expected bytes..."
                    } else {
                        "$modePrefix — receiving optical packet..."
                    },
                    R.color.optical_scanner_accent_amber,
                )
            }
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
