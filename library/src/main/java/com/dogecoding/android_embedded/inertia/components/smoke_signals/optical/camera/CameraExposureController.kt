package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.TonemapCurve
import android.util.Log
import android.util.Range
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Manages Camera2 manual-sensor exposure (shutter + ISO + fixed linear tonemap + locked AWB/NR/edge),
 * seek-mode auto-exposure ranging across [AUTO_EXPOSURE_LADDER], and CameraX auto-exposure fallback.
 */
internal class CameraExposureController(
    private val telemetryFlow: MutableStateFlow<CameraTelemetry>,
) {
    @Volatile
    var isAeLocked: Boolean = false
        private set

    @Volatile
    var currentEvIndex: Int = 0
        private set

    @Volatile
    var supportsManualSensor: Boolean = false
        private set

    @Volatile
    var manualExposureActive: Boolean = false
        private set

    @Volatile
    var hardwareIsoRange: Range<Int> = Range(0, 0)
        private set

    @Volatile
    var hardwareExpRangeNs: Range<Long> = Range(0L, 0L)
        private set

    @Volatile
    var currentIso: Int = 0
        private set

    @Volatile
    var currentExposureTimeNs: Long = CameraConfig.DEFAULT_MANUAL_EXPOSURE_NS
        private set

    @Volatile
    var autoExposureRangingEnabled: Boolean = true
        private set

    @Volatile
    private var appliedFpsRange: Range<Int>? = null

    @Volatile
    private var targetFrameDurationNs: Long = 16_666_667L

    @Volatile
    private var fixedManualTonemapCurve: TonemapCurve? = null

    @Volatile
    private var supportsAwbDaylight: Boolean = false

    @Volatile
    private var supportsAwbLock: Boolean = false

    @Volatile
    private var supportsPostRawBoost: Boolean = false

    @Volatile
    private var supportsSceneModeDisabled: Boolean = false

    @Volatile
    private var preferredNoiseReductionMode: Int? = null

    @Volatile
    private var supportsEdgeModeOff: Boolean = false

    @Volatile
    private var currentAutoExposureStepIndex: Int = DEFAULT_AUTO_EXPOSURE_STEP_INDEX

    @Volatile
    private var lastAutoRangingStepNs: Long = 0L

    @Volatile
    private var lastAutoRangingBlockedNs: Long = 0L

    data class BoundExposureInit(
        val supportsManualExposure: Boolean,
        val manualExposureActive: Boolean,
        val autoExposureRangingActive: Boolean,
        val currentExposureTimeNs: Long,
        val exposureTimeRangeNs: Range<Long>,
        val currentIso: Int,
        val isoRange: Range<Int>,
        val exposureCompensationRange: Range<Int>,
        val currentExposureCompensationIndex: Int,
    )

    @OptIn(ExperimentalCamera2Interop::class)
    fun initializeForBoundCamera(
        camera: Camera,
        config: CameraConfig,
        selectedFpsRange: Range<Int>?,
        targetFrameDurationNs: Long,
    ): BoundExposureInit {
        appliedFpsRange = selectedFpsRange
        this.targetFrameDurationNs = targetFrameDurationNs
        isAeLocked = false

        val c2Info = Camera2CameraInfo.from(camera.cameraInfo)
        val capabilities = c2Info.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        val aeModes = c2Info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)
        val isoRange = c2Info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val expRange = c2Info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val tonemapModes = c2Info.getCameraCharacteristic(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
        val maxCurvePoints = c2Info.getCameraCharacteristic(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0
        val awbModes = c2Info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
        val awbLockAvail = c2Info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true
        val postRawRange = c2Info.getCameraCharacteristic(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)
        val sceneModes = c2Info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
        val nrModes = c2Info.getCameraCharacteristic(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        val edgeModes = c2Info.getCameraCharacteristic(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)

        val hasContrastCurve = tonemapModes?.contains(CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE) == true
        fixedManualTonemapCurve = if (hasContrastCurve) {
            val pts = CameraStreamSelector.buildFixedGammaCurvePoints(
                maxCurvePoints = maxCurvePoints,
                gamma = CameraStreamSelector.MANUAL_TONEMAP_GAMMA,
            )
            TonemapCurve(pts, pts, pts)
        } else {
            null
        }
        supportsAwbDaylight = awbModes?.contains(CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT) == true
        supportsAwbLock = awbLockAvail
        supportsPostRawBoost = postRawRange != null && 100 in postRawRange.lower..postRawRange.upper
        supportsSceneModeDisabled = sceneModes?.contains(CaptureRequest.CONTROL_SCENE_MODE_DISABLED) == true
        preferredNoiseReductionMode = when {
            nrModes?.contains(CaptureRequest.NOISE_REDUCTION_MODE_OFF) == true ->
                CaptureRequest.NOISE_REDUCTION_MODE_OFF
            nrModes?.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL) == true ->
                CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
            else -> null
        }
        supportsEdgeModeOff = edgeModes?.contains(CaptureRequest.EDGE_MODE_OFF) == true

        val hasManual = capabilities?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true &&
            aeModes?.contains(CaptureRequest.CONTROL_AE_MODE_OFF) == true &&
            isoRange != null &&
            expRange != null

        supportsManualSensor = hasManual
        hardwareIsoRange = isoRange ?: Range(0, 0)
        hardwareExpRangeNs = expRange ?: Range(0L, 0L)

        val exposureState = camera.cameraInfo.exposureState
        val evRange = if (exposureState.isExposureCompensationSupported) {
            exposureState.exposureCompensationRange
        } else {
            Range(0, 0)
        }

        val targetEv = if (config.autoNegativeEvBias && exposureState.isExposureCompensationSupported && evRange.lower < 0) {
            evRange.lower
        } else {
            config.exposureCompensationIndex
        }
        val clampedEv = targetEv.coerceIn(evRange.lower, evRange.upper)
        currentEvIndex = clampedEv

        if (hasManual && config.manualExposureEnabled) {
            manualExposureActive = true
            currentIso = hardwareIsoRange.lower
            val maxSafeShutterNs = min(hardwareExpRangeNs.upper, targetFrameDurationNs)
            currentExposureTimeNs = config.manualExposureTimeNs.coerceIn(
                hardwareExpRangeNs.lower,
                max(hardwareExpRangeNs.lower, maxSafeShutterNs),
            )
            autoExposureRangingEnabled = (config.manualExposureTimeNs == CameraConfig.DEFAULT_MANUAL_EXPOSURE_NS)
            currentAutoExposureStepIndex = DEFAULT_AUTO_EXPOSURE_STEP_INDEX
            lastAutoRangingStepNs = 0L
            lastAutoRangingBlockedNs = 0L
            applyManualSensorOptions(camera)
            Log.i(
                TAG,
                "Manual sensor exposure active: iso=$currentIso shutterUs=${currentExposureTimeNs / 1000L} frameDurUs=${targetFrameDurationNs / 1000L} autoRange=$autoExposureRangingEnabled",
            )
        } else {
            manualExposureActive = false
            currentIso = hardwareIsoRange.lower
            currentExposureTimeNs = config.manualExposureTimeNs
            applyAutoExposureOptions(camera, evIndex = clampedEv, aeLocked = false, startCenterMetering = true)
            Log.i(
                TAG,
                "Auto-exposure fallback active: hasManual=$hasManual ev=$clampedEv",
            )
        }

        return BoundExposureInit(
            supportsManualExposure = hasManual,
            manualExposureActive = manualExposureActive,
            autoExposureRangingActive = manualExposureActive && autoExposureRangingEnabled,
            currentExposureTimeNs = currentExposureTimeNs,
            exposureTimeRangeNs = hardwareExpRangeNs,
            currentIso = currentIso,
            isoRange = hardwareIsoRange,
            exposureCompensationRange = evRange,
            currentExposureCompensationIndex = clampedEv,
        )
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun setManualExposureEnabled(camera: Camera?, enabled: Boolean) {
        val cam = camera ?: return
        val wantManual = enabled && supportsManualSensor
        if (manualExposureActive == wantManual) return
        manualExposureActive = wantManual
        if (wantManual) {
            autoExposureRangingEnabled = true
            currentAutoExposureStepIndex = DEFAULT_AUTO_EXPOSURE_STEP_INDEX
            lastAutoRangingStepNs = 0L
            lastAutoRangingBlockedNs = 0L
            val (expNs, iso) = resolveExposureStep(
                stepIndex = currentAutoExposureStepIndex,
                minIso = hardwareIsoRange.lower,
                maxIso = hardwareIsoRange.upper,
                minExpNs = hardwareExpRangeNs.lower,
                maxExpNs = hardwareExpRangeNs.upper,
                targetFrameDurationNs = targetFrameDurationNs,
            )
            currentExposureTimeNs = expNs
            currentIso = iso
            applyManualSensorOptions(cam)
            telemetryFlow.update {
                it.copy(
                    manualExposureActive = true,
                    autoExposureRangingActive = true,
                    currentIso = currentIso,
                    currentExposureTimeNs = currentExposureTimeNs,
                    exposureLocked = true,
                )
            }
        } else {
            isAeLocked = false
            applyAutoExposureOptions(cam, evIndex = currentEvIndex, aeLocked = false, startCenterMetering = true)
            telemetryFlow.update {
                it.copy(
                    manualExposureActive = false,
                    autoExposureRangingActive = false,
                    exposureLocked = false,
                )
            }
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun resetAutoExposureRanging(camera: Camera?) {
        val cam = camera ?: return
        if (!supportsManualSensor) return
        manualExposureActive = true
        autoExposureRangingEnabled = true
        currentAutoExposureStepIndex = DEFAULT_AUTO_EXPOSURE_STEP_INDEX
        lastAutoRangingStepNs = 0L
        lastAutoRangingBlockedNs = 0L
        val (expNs, iso) = resolveExposureStep(
            stepIndex = currentAutoExposureStepIndex,
            minIso = hardwareIsoRange.lower,
            maxIso = hardwareIsoRange.upper,
            minExpNs = hardwareExpRangeNs.lower,
            maxExpNs = hardwareExpRangeNs.upper,
            targetFrameDurationNs = targetFrameDurationNs,
        )
        currentExposureTimeNs = expNs
        currentIso = iso
        applyManualSensorOptions(cam)
        telemetryFlow.update {
            it.copy(
                manualExposureActive = true,
                autoExposureRangingActive = true,
                currentExposureTimeNs = expNs,
                currentIso = iso,
                exposureLocked = true,
            )
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun setManualExposureTimeNs(camera: Camera?, exposureTimeNs: Long) {
        setManualExposure(camera = camera, exposureTimeNs = exposureTimeNs, iso = hardwareIsoRange.lower)
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun setManualExposure(camera: Camera?, exposureTimeNs: Long, iso: Int) {
        val cam = camera ?: return
        if (!supportsManualSensor) return
        autoExposureRangingEnabled = false
        val maxSafeShutterNs = min(hardwareExpRangeNs.upper, targetFrameDurationNs)
        val clampedNs = exposureTimeNs.coerceIn(
            hardwareExpRangeNs.lower,
            max(hardwareExpRangeNs.lower, maxSafeShutterNs),
        )
        val clampedIso = iso.coerceIn(
            hardwareIsoRange.lower,
            max(hardwareIsoRange.lower, hardwareIsoRange.upper),
        )
        currentExposureTimeNs = clampedNs
        currentIso = clampedIso
        if (!manualExposureActive) {
            manualExposureActive = true
        }
        applyManualSensorOptions(cam)
        telemetryFlow.update {
            it.copy(
                manualExposureActive = true,
                autoExposureRangingActive = false,
                currentExposureTimeNs = clampedNs,
                currentIso = clampedIso,
                exposureLocked = true,
            )
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun setManualExposurePreset(camera: Camera?, presetIndex: Int) {
        if (!supportsManualSensor) return
        val (expNs, iso) = CameraConfig.resolveManualExposurePreset(
            presetIndex = presetIndex,
            minIso = hardwareIsoRange.lower,
            maxIso = hardwareIsoRange.upper,
            minExpNs = hardwareExpRangeNs.lower,
            maxExpNs = hardwareExpRangeNs.upper,
            targetFrameDurationNs = targetFrameDurationNs,
        )
        setManualExposure(camera = camera, exposureTimeNs = expNs, iso = iso)
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun updateSeekExposureHint(
        camera: Camera?,
        framePeakNorm: Float,
        frameMedianNorm: Float,
        allowAdjust: Boolean,
        timestampNs: Long,
    ) {
        val cam = camera ?: return
        if (!manualExposureActive || !supportsManualSensor || !autoExposureRangingEnabled) return
        if (!allowAdjust) {
            lastAutoRangingBlockedNs = timestampNs
            return
        }
        if (lastAutoRangingBlockedNs > 0L &&
            timestampNs - lastAutoRangingBlockedNs < AUTO_RANGING_QUIET_AFTER_LOCK_NS
        ) {
            return
        }
        if (lastAutoRangingStepNs > 0L &&
            timestampNs - lastAutoRangingStepNs < AUTO_RANGING_STEP_INTERVAL_NS
        ) {
            return
        }

        val nextStep = chooseNextAutoExposureStep(
            currentIndex = currentAutoExposureStepIndex,
            framePeakNorm = framePeakNorm,
            frameMedianNorm = frameMedianNorm,
        )
        if (nextStep == currentAutoExposureStepIndex) return

        val (nextExpNs, nextIso) = resolveExposureStep(
            stepIndex = nextStep,
            minIso = hardwareIsoRange.lower,
            maxIso = hardwareIsoRange.upper,
            minExpNs = hardwareExpRangeNs.lower,
            maxExpNs = hardwareExpRangeNs.upper,
            targetFrameDurationNs = targetFrameDurationNs,
        )
        currentAutoExposureStepIndex = nextStep
        lastAutoRangingStepNs = timestampNs
        if (nextExpNs == currentExposureTimeNs && nextIso == currentIso) return

        currentExposureTimeNs = nextExpNs
        currentIso = nextIso
        applyManualSensorOptions(cam)
        Log.i(
            TAG,
            String.format(
                Locale.US,
                "Auto-ranging manual exposure (seek): step=%d shutterUs=%d iso=%d (peak=%.2f med=%.2f)",
                nextStep,
                nextExpNs / 1_000L,
                nextIso,
                framePeakNorm,
                frameMedianNorm,
            ),
        )
        telemetryFlow.update {
            it.copy(
                currentExposureTimeNs = nextExpNs,
                currentIso = nextIso,
            )
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun setExposureLocked(camera: Camera?, locked: Boolean) {
        if (manualExposureActive) return
        if (isAeLocked == locked) return
        val cam = camera ?: return
        isAeLocked = locked
        applyAutoExposureOptions(cam, evIndex = currentEvIndex, aeLocked = locked, startCenterMetering = false)
        telemetryFlow.update { it.copy(exposureLocked = locked) }
    }

    fun setExposureCompensationIndex(camera: Camera?, index: Int) {
        val cam = camera ?: return
        val exposureState = cam.cameraInfo.exposureState
        if (!exposureState.isExposureCompensationSupported) return
        val clamped = index.coerceIn(
            exposureState.exposureCompensationRange.lower,
            exposureState.exposureCompensationRange.upper,
        )
        currentEvIndex = clamped
        if (!manualExposureActive) {
            applyAutoExposureOptions(cam, evIndex = clamped, aeLocked = isAeLocked, startCenterMetering = false)
        }
        telemetryFlow.update { it.copy(currentExposureCompensationIndex = clamped) }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun applyManualSensorOptions(camera: Camera) {
        try {
            val frameDuration = max(targetFrameDurationNs, currentExposureTimeNs)
            val builder = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                .setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, currentIso)
                .setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, currentExposureTimeNs)
                .setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, frameDuration)
            fixedManualTonemapCurve?.let { curve ->
                builder.setCaptureRequestOption(
                    CaptureRequest.TONEMAP_MODE,
                    CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE,
                )
                builder.setCaptureRequestOption(CaptureRequest.TONEMAP_CURVE, curve)
            }
            if (supportsAwbDaylight) {
                builder.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AWB_MODE,
                    CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
                )
            } else if (supportsAwbLock) {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
            }
            if (supportsPostRawBoost) {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, 100)
            }
            if (supportsSceneModeDisabled) {
                builder.setCaptureRequestOption(
                    CaptureRequest.CONTROL_SCENE_MODE,
                    CaptureRequest.CONTROL_SCENE_MODE_DISABLED,
                )
            }
            preferredNoiseReductionMode?.let { nrMode ->
                builder.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, nrMode)
            }
            if (supportsEdgeModeOff) {
                builder.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            }
            Camera2CameraControl.from(camera.cameraControl).setCaptureRequestOptions(builder.build())
        } catch (_: Throwable) {
            manualExposureActive = false
            applyAutoExposureOptions(camera, evIndex = currentEvIndex, aeLocked = false, startCenterMetering = true)
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun applyAutoExposureOptions(
        camera: Camera,
        evIndex: Int,
        aeLocked: Boolean,
        startCenterMetering: Boolean,
    ) {
        try {
            val builder = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            if (fixedManualTonemapCurve != null) {
                builder.setCaptureRequestOption(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_FAST)
            }
            if (supportsAwbLock) {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, false)
            }
            appliedFpsRange?.let { fpsRange ->
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            }
            if (camera.cameraInfo.exposureState.isExposureCompensationSupported) {
                camera.cameraControl.setExposureCompensationIndex(evIndex)
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
            }
            Camera2CameraControl.from(camera.cameraControl).setCaptureRequestOptions(builder.build())

            if (startCenterMetering) {
                val meteringFactory = SurfaceOrientedMeteringPointFactory(1f, 1f)
                val centerPoint = meteringFactory.createPoint(0.5f, 0.5f, 0.28f)
                val aeAction = FocusMeteringAction.Builder(centerPoint, FocusMeteringAction.FLAG_AE)
                    .disableAutoCancel()
                    .build()
                camera.cameraControl.startFocusAndMetering(aeAction)
            }
        } catch (_: Throwable) {
            // Best-effort Camera2 interop
        }
    }

    companion object {
        private const val TAG = "OpticalCamera"

        data class ManualExposureStep(
            val shutterUs: Long,
            val isoMultiplier: Int,
            val minIsoFloor: Int = 0,
        )

        val AUTO_EXPOSURE_LADDER: List<ManualExposureStep> = listOf(
            ManualExposureStep(shutterUs = 1_000L, isoMultiplier = 1, minIsoFloor = 0),
            ManualExposureStep(shutterUs = 2_500L, isoMultiplier = 1, minIsoFloor = 0),
            ManualExposureStep(shutterUs = 5_000L, isoMultiplier = 1, minIsoFloor = 0),
            ManualExposureStep(shutterUs = 10_000L, isoMultiplier = 1, minIsoFloor = 0),
            ManualExposureStep(shutterUs = 10_000L, isoMultiplier = 2, minIsoFloor = 100),
            ManualExposureStep(shutterUs = 10_000L, isoMultiplier = 4, minIsoFloor = 200),
            ManualExposureStep(shutterUs = 10_000L, isoMultiplier = 8, minIsoFloor = 400),
            ManualExposureStep(shutterUs = 10_000L, isoMultiplier = 16, minIsoFloor = 800),
            ManualExposureStep(shutterUs = 10_000L, isoMultiplier = 32, minIsoFloor = 1600),
        )

        const val DEFAULT_AUTO_EXPOSURE_STEP_INDEX = 1

        fun resolveExposureStep(
            stepIndex: Int,
            minIso: Int,
            maxIso: Int,
            minExpNs: Long,
            maxExpNs: Long,
            targetFrameDurationNs: Long,
        ): Pair<Long, Int> {
            val step = AUTO_EXPOSURE_LADDER[stepIndex.coerceIn(AUTO_EXPOSURE_LADDER.indices)]
            val maxSafeShutterNs = min(maxExpNs, targetFrameDurationNs)
            val expNs = (step.shutterUs * 1_000L).coerceIn(
                minExpNs,
                max(minExpNs, maxSafeShutterNs),
            )
            val targetIso = max(minIso * step.isoMultiplier, step.minIsoFloor)
            val iso = targetIso.coerceIn(minIso, max(minIso, maxIso))
            return expNs to iso
        }

        fun chooseNextAutoExposureStep(
            currentIndex: Int,
            framePeakNorm: Float,
            frameMedianNorm: Float,
            ladderSize: Int = AUTO_EXPOSURE_LADDER.size,
        ): Int {
            val lastIdx = (ladderSize - 1).coerceAtLeast(0)
            val idx = currentIndex.coerceIn(0, lastIdx)
            return when {
                framePeakNorm < AUTO_RANGING_LOW_PEAK_THRESHOLD && idx < lastIdx -> idx + 1
                framePeakNorm >= AUTO_RANGING_CLIP_PEAK_THRESHOLD &&
                    frameMedianNorm > AUTO_RANGING_CLIP_MEDIAN_THRESHOLD &&
                    idx > 0 -> idx - 1
                else -> idx
            }
        }

        private const val AUTO_RANGING_LOW_PEAK_THRESHOLD = 0.22f
        private const val AUTO_RANGING_CLIP_PEAK_THRESHOLD = 0.96f
        private const val AUTO_RANGING_CLIP_MEDIAN_THRESHOLD = 0.35f
        private const val AUTO_RANGING_STEP_INTERVAL_NS = 450_000_000L
        private const val AUTO_RANGING_QUIET_AFTER_LOCK_NS = 900_000_000L
    }
}
