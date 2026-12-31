package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.ui

import android.content.Context
import android.util.Log
import androidx.camera.core.Preview
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dogecoding.android_embedded.inertia.components.smoke_signals.ReceiverStatus
import com.dogecoding.android_embedded.inertia.components.smoke_signals.ScannerNotificationEvent
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.camera.CameraCaptureController
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.camera.CameraConfig
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.camera.CameraTelemetry
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.OpticalReceiverPipeline
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.ReceiverPipelineState
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BitOrderMode
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobLayoutPreset
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobRole
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.LaneCountMode
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.OpticalStripTracker
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.RoiBlobSampler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

data class OpticalScannerUiState(
    val pipeline: ReceiverPipelineState = ReceiverPipelineState(),
    val camera: CameraTelemetry = CameraTelemetry(),
    val selectedLayoutPreset: BlobLayoutPreset = BlobLayoutPreset.HORIZONTAL_STRIP,
    val laneCountMode: LaneCountMode = LaneCountMode.AUTO,
    val bitOrderMode: BitOrderMode = BitOrderMode.AUTO,
    val autoTrackingEnabled: Boolean = true,
    val dampenedManualCapture: Boolean = true,
    val exposurePresetIndex: Int = CameraConfig.DEFAULT_EXPOSURE_PRESET_INDEX,
    val zoomFactor: Int = CameraConfig.DEFAULT_ZOOM_FACTOR,
    val controlsExpanded: Boolean = false,
    val rotationLocked: Boolean = true,
    val debugMode: Boolean = false,
    val lastHandledCaptureSeq: Long = 0L,
    val lastHandledStreamSessionId: Long = 0L,
)

/**
 * Reusable ViewModel that wires [CameraCaptureController] to [OpticalReceiverPipeline],
 * exposes live [OpticalScannerUiState] and [ScannerNotificationEvent] streams, and handles
 * camera exposure/zoom/layout/debug controls for [OpticalScannerFragment].
 */
open class OpticalScannerViewModel : ViewModel() {

    var debugLogTag: String = DEFAULT_DBG_TAG

    private val cameraController: CameraCaptureController by lazy {
        CameraCaptureController(onLuminanceFrame = pipeline::onFrame)
    }

    private val pipeline = OpticalReceiverPipeline(
        blobSampler = RoiBlobSampler(autoAdaptive = true),
        blobDetector = OpticalStripTracker(),
        onDebugLog = { msg -> Log.d(debugLogTag, msg) },
        onExposureLockRequested = { locked -> cameraController.setExposureLocked(locked) },
        onSeekExposureHint = { peak, median, allowAdjust, tsNs ->
            cameraController.updateSeekExposureHint(
                framePeakNorm = peak,
                frameMedianNorm = median,
                allowAdjust = allowAdjust,
                timestampNs = tsNs,
            )
        },
        alwaysBuildDebugTelemetry = false,
    )

    val scannerEvents: SharedFlow<ScannerNotificationEvent> = pipeline.events

    private data class ControlPrefs(
        val selectedLayoutPreset: BlobLayoutPreset = BlobLayoutPreset.HORIZONTAL_STRIP,
        val laneCountMode: LaneCountMode = LaneCountMode.AUTO,
        val bitOrderMode: BitOrderMode = BitOrderMode.AUTO,
        val autoTrackingEnabled: Boolean = true,
        val dampenedManualCapture: Boolean = true,
        val exposurePresetIndex: Int = CameraConfig.DEFAULT_EXPOSURE_PRESET_INDEX,
        val manualExposureUserSelected: Boolean = false,
        val zoomFactor: Int = CameraConfig.DEFAULT_ZOOM_FACTOR,
        val controlsExpanded: Boolean = false,
        val rotationLocked: Boolean = true,
        val debugMode: Boolean = false,
        val lastHandledCaptureSeq: Long = 0L,
        val lastHandledStreamSessionId: Long = 0L,
    )

    private val controlPrefs = MutableStateFlow(ControlPrefs())

    val uiState: StateFlow<OpticalScannerUiState> = combine(
        pipeline.state,
        cameraController.telemetry,
        controlPrefs,
    ) { pipelineState, cameraTelemetry, prefs ->
        val syncedExposureIdx = if (cameraTelemetry.manualExposureActive && cameraTelemetry.currentExposureTimeNs > 0L) {
            CameraConfig.nearestExposurePresetIndex(
                exposureTimeNs = cameraTelemetry.currentExposureTimeNs,
                iso = cameraTelemetry.currentIso,
                minIso = cameraTelemetry.isoRange.lower,
            )
        } else {
            prefs.exposurePresetIndex
        }
        OpticalScannerUiState(
            pipeline = pipelineState,
            camera = cameraTelemetry,
            selectedLayoutPreset = prefs.selectedLayoutPreset,
            laneCountMode = prefs.laneCountMode,
            bitOrderMode = prefs.bitOrderMode,
            autoTrackingEnabled = prefs.autoTrackingEnabled,
            dampenedManualCapture = prefs.dampenedManualCapture,
            exposurePresetIndex = syncedExposureIdx,
            zoomFactor = if (cameraTelemetry.isBound) cameraTelemetry.zoomFactor else prefs.zoomFactor,
            controlsExpanded = prefs.controlsExpanded,
            rotationLocked = prefs.rotationLocked,
            debugMode = prefs.debugMode,
            lastHandledCaptureSeq = prefs.lastHandledCaptureSeq,
            lastHandledStreamSessionId = prefs.lastHandledStreamSessionId,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = OpticalScannerUiState(),
    )

    private var userPausedScanning: Boolean = false

    init {
        viewModelScope.launch {
            cameraController.telemetry.collect { cam ->
                if (cam.unsupportedFps) {
                    pipeline.setArmed(false)
                }
            }
        }
    }

    fun bindCamera(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
    ) {
        val prefs = controlPrefs.value
        val preset = CameraConfig.EXPOSURE_PRESETS[
            prefs.exposurePresetIndex.coerceIn(CameraConfig.EXPOSURE_PRESETS.indices),
        ]
        viewModelScope.launch {
            cameraController.bind(
                context = context.applicationContext,
                lifecycleOwner = lifecycleOwner,
                surfaceProvider = surfaceProvider,
                config = CameraConfig(
                    targetFps = CameraConfig.DEFAULT_MIN_REQUIRED_FPS,
                    minRequiredFps = CameraConfig.DEFAULT_MIN_REQUIRED_FPS,
                    manualExposureEnabled = prefs.dampenedManualCapture,
                    manualExposureTimeNs = preset.shutterUs * 1_000L,
                    autoNegativeEvBias = true,
                    zoomFactor = prefs.zoomFactor,
                ),
            )
            if (cameraController.telemetry.value.unsupportedFps) {
                pipeline.setArmed(false)
            } else {
                if (!userPausedScanning && pipeline.state.value.status == ReceiverStatus.DISARMED) {
                    pipeline.setArmed(true)
                }
                if (prefs.dampenedManualCapture && prefs.manualExposureUserSelected) {
                    cameraController.setManualExposurePreset(prefs.exposurePresetIndex)
                }
            }
        }
    }

    fun updateViewportSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            cameraController.setViewportSize(width, height)
        }
    }

    /**
     * Temporarily pauses frame decoding (e.g. while a modal dialog covers the scanner),
     * automatically resuming continuous scanning when unpaused.
     */
    fun setScanningPaused(paused: Boolean) {
        userPausedScanning = paused
        cameraController.setFpsGuardPaused(paused)
        if (paused) {
            pipeline.setArmed(false)
        } else if (!cameraController.telemetry.value.unsupportedFps) {
            val currentlyPaused = pipeline.state.value.status == ReceiverStatus.DISARMED
            if (currentlyPaused) {
                pipeline.setArmed(true)
            }
        }
    }

    fun selectLayoutPreset(preset: BlobLayoutPreset) {
        val laneCount = controlPrefs.value.laneCountMode.laneCount ?: BlobRole.entries.size
        controlPrefs.update { it.copy(selectedLayoutPreset = preset) }
        pipeline.setRegions(preset.regionsForLanes(laneCount, BlobLayoutPreset.DEFAULT_SPAN))
    }

    fun selectLaneCountMode(mode: LaneCountMode) {
        val preset = controlPrefs.value.selectedLayoutPreset
        controlPrefs.update { it.copy(laneCountMode = mode) }
        pipeline.setRegions(
            preset.regionsForLanes(mode.laneCount ?: BlobRole.entries.size, BlobLayoutPreset.DEFAULT_SPAN),
        )
        pipeline.setLaneCountMode(mode)
    }

    fun setAutoTrackingEnabled(enabled: Boolean) {
        controlPrefs.update { it.copy(autoTrackingEnabled = enabled) }
        pipeline.setAutoTrackingEnabled(enabled)
    }

    fun setDampenedManualCapture(enabled: Boolean) {
        controlPrefs.update { it.copy(dampenedManualCapture = enabled) }
        cameraController.setManualExposureEnabled(enabled)
    }

    fun updateExposurePresetIndex(index: Int) {
        val clamped = index.coerceIn(CameraConfig.EXPOSURE_PRESETS.indices)
        controlPrefs.update {
            it.copy(
                dampenedManualCapture = true,
                exposurePresetIndex = clamped,
                manualExposureUserSelected = true,
            )
        }
        cameraController.setManualExposurePreset(clamped)
    }

    fun enableAutoShutterRanging() {
        controlPrefs.update {
            it.copy(
                dampenedManualCapture = true,
                exposurePresetIndex = CameraConfig.DEFAULT_EXPOSURE_PRESET_INDEX,
                manualExposureUserSelected = false,
            )
        }
        cameraController.resetAutoExposureRanging()
    }

    fun selectBitOrderMode(mode: BitOrderMode) {
        controlPrefs.update { it.copy(bitOrderMode = mode) }
        pipeline.setBitOrderMode(mode)
    }

    fun updateExposureCompensation(index: Int) {
        cameraController.setExposureCompensationIndex(index)
    }

    fun setZoomFactor(zoomFactor: Int): Int {
        val applied = cameraController.setIntegerZoom(zoomFactor)
        controlPrefs.update { it.copy(zoomFactor = applied) }
        return applied
    }

    fun toggleControlsExpanded() {
        controlPrefs.update { it.copy(controlsExpanded = !it.controlsExpanded) }
    }

    fun toggleRotationLocked(): Boolean {
        var nowLocked = true
        controlPrefs.update {
            nowLocked = !it.rotationLocked
            it.copy(rotationLocked = nowLocked)
        }
        return nowLocked
    }

    fun toggleDebugMode(): Boolean {
        var enabled = false
        controlPrefs.update {
            enabled = !it.debugMode
            it.copy(debugMode = enabled)
        }
        pipeline.debugLoggingEnabled = enabled
        return enabled
    }

    fun clearDebugBuffers() {
        pipeline.clearDebugHistory()
    }

    fun markCaptureHandled(captureSeq: Long) {
        controlPrefs.update { it.copy(lastHandledCaptureSeq = captureSeq) }
    }

    fun markStreamStartedHandled(sessionId: Long) {
        controlPrefs.update { it.copy(lastHandledStreamSessionId = sessionId) }
    }

    fun buildDebugReport(reportTitle: String = "Optical Debug"): String {
        val s = uiState.value
        val p = s.pipeline
        val d = p.debug
        val lums = p.latestSnapshot?.channels?.mapIndexed { idx, ch ->
            val net = (ch.luminance * 255f).toInt()
            val raw = (ch.rawLuminance * 255f).toInt()
            val bg = (ch.backgroundLuminance * 255f).toInt()
            "S$idx:$net(r$raw/b$bg)${if (ch.isHigh) "*" else ""}"
        }?.joinToString(" ") ?: "(none)"

        val expDesc = if (s.camera.manualExposureActive) {
            String.format(
                Locale.US,
                "MAN(%.2fms ISO%d)",
                s.camera.currentExposureTimeNs / 1_000_000.0,
                s.camera.currentIso,
            )
        } else {
            "AE(${if (s.camera.exposureLocked) "LOCK" else "AUTO"} EV=${s.camera.currentExposureCompensationIndex})"
        }

        return buildString {
            appendLine("=== $reportTitle ===")
            appendLine(
                String.format(
                    Locale.US,
                    "FPS=%.1f (applied=%s) dt=%.1fms rot=%d° zoom=%dx view=%s img=%s exp=%s",
                    s.camera.measuredFps,
                    s.camera.appliedFpsRange?.toString() ?: "default",
                    d.frameDtMs,
                    d.rotationDegrees,
                    s.camera.zoomFactor,
                    d.viewportResolution,
                    d.uprightFrameResolution,
                    expDesc,
                ),
            )
            appendLine(
                String.format(
                    Locale.US,
                    "Discovery=%s profile=%s agg=%d (lo=%d hi=%d)",
                    d.discoveryStage.label,
                    d.activeProfile?.label ?: "-",
                    (d.aggregateBrightness * 255f).toInt(),
                    (d.discoveryLowLevel * 255f).toInt(),
                    (d.discoveryHighLevel * 255f).toInt(),
                ),
            )
            appendLine(
                String.format(
                    Locale.US,
                    "Track=%s (ang=%.1f° pitch=%.1fpx c=%.2f lit=%d) | AutoBright=%s (cal=%s off=%d on=%d thr=%d)",
                    d.trackingStatus.label,
                    d.stripAngleDeg,
                    d.stripPitchPx,
                    d.perspectiveC,
                    d.litSlotCount,
                    if (d.adaptive.enabled) "ON" else "OFF",
                    if (d.adaptive.calibrated) "Y" else "N",
                    (d.adaptive.globalOff * 255f).toInt(),
                    (d.adaptive.globalOn * 255f).toInt(),
                    (d.adaptive.effectiveThreshold * 255f).toInt(),
                ),
            )
            appendLine(
                String.format(
                    Locale.US,
                    "Layout=%s lanes=%s bitOrder=%s",
                    s.selectedLayoutPreset.name,
                    s.laneCountMode.shortLabel,
                    s.bitOrderMode.name,
                ),
            )
            appendLine("Lanes: $lums")
            appendLine(
                String.format(
                    Locale.US,
                    "Parallel: mask=0x%X groups=%d bit=%d/5",
                    d.liveLaneMask,
                    d.parallelGroupsDecoded,
                    d.parallelGroupBitCount,
                ),
            )
            if (d.monochromeRecentHexBytes.isNotEmpty()) {
                appendLine("MONO [rx=${d.monochromeBytesReceived}/${d.monochromeExpectedBytes ?: "?"}]: ${d.monochromeRecentHexBytes.joinToString(" ")}")
            }
            appendLine("FWD [${d.forwardLane.status} grps=${d.forwardLane.groupsDecoded} err=${d.forwardLane.lastError ?: "-"}]: ${d.forwardLane.recentHexBytes.joinToString(" ")}")
            appendLine("REV [${d.reversedLane.status} grps=${d.reversedLane.groupsDecoded} err=${d.reversedLane.lastError ?: "-"}]: ${d.reversedLane.recentHexBytes.joinToString(" ")}")
        }
    }

    override fun onCleared() {
        super.onCleared()
        cameraController.shutdown()
    }

    companion object {
        private const val DEFAULT_DBG_TAG = "OpticalScannerDbg"
    }
}
