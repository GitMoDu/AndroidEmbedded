package com.dogecoding.android_embedded.inertia.components.optical_output.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.TonemapCurve
import android.os.Build
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.concurrent.futures.await
import androidx.lifecycle.LifecycleOwner
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.LuminanceFrame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Manages the CameraX lifecycle for high-FPS (`> 60 fps` when supported, else `60 fps`) dampened
 * optical capture.
 */
class CameraCaptureController(
    private val onLuminanceFrame: (LuminanceFrame) -> Unit,
) {
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Inertia-OpticalAnalysis").apply {
            priority = Thread.MAX_PRIORITY
        }
    }

    private val _telemetry = MutableStateFlow(CameraTelemetry())
    val telemetry: StateFlow<CameraTelemetry> = _telemetry.asStateFlow()

    private var boundCamera: Camera? = null
    private var gyroTracker: GyroMotionTracker? = null

    @Volatile
    private var viewportWidth: Int = 0

    @Volatile
    private var viewportHeight: Int = 0

    @Volatile
    private var isAeLocked: Boolean = false

    @Volatile
    private var currentEvIndex: Int = 0

    @Volatile
    private var supportsManualSensor: Boolean = false

    @Volatile
    private var manualExposureActive: Boolean = false

    @Volatile
    private var hardwareIsoRange: Range<Int> = Range(0, 0)

    @Volatile
    private var hardwareExpRangeNs: Range<Long> = Range(0L, 0L)

    @Volatile
    private var currentIso: Int = 0

    @Volatile
    private var currentExposureTimeNs: Long = CameraConfig.DEFAULT_MANUAL_EXPOSURE_NS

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
    private var currentZoomFactor: Int = CameraConfig.DEFAULT_ZOOM_FACTOR

    @Volatile
    private var availableIntegerZooms: List<Int> = listOf(CameraConfig.DEFAULT_ZOOM_FACTOR)

    @Volatile
    private var lastConfirmedZoomRatio: Float = 1f

    @Volatile
    private var autoExposureRangingEnabled: Boolean = true

    @Volatile
    private var currentAutoExposureStepIndex: Int = DEFAULT_AUTO_EXPOSURE_STEP_INDEX

    @Volatile
    private var lastAutoRangingStepNs: Long = 0L

    @Volatile
    private var lastAutoRangingBlockedNs: Long = 0L

    @Volatile
    private var lastLoggedCaptureSummary: String? = null

    private val captureResultCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val aeMode = result.get(CaptureResult.CONTROL_AE_MODE)
            val expUs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.div(1_000L)
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val frameDurUs = result.get(CaptureResult.SENSOR_FRAME_DURATION)?.div(1_000L)
            val tonemapMode = result.get(CaptureResult.TONEMAP_MODE)
            val awbMode = result.get(CaptureResult.CONTROL_AWB_MODE)
            val postRaw = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST)
            val nrMode = result.get(CaptureResult.NOISE_REDUCTION_MODE)
            val edgeMode = result.get(CaptureResult.EDGE_MODE)
            val zoomRatio = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                result.get(CaptureResult.CONTROL_ZOOM_RATIO)
            } else {
                null
            }
            if (zoomRatio != null && zoomRatio.isFinite() && zoomRatio >= 0.5f) {
                if (abs(zoomRatio - lastConfirmedZoomRatio) >= 0.02f) {
                    lastConfirmedZoomRatio = zoomRatio
                    _telemetry.update { it.copy(confirmedZoomRatio = zoomRatio) }
                }
            }
            val zoomStr = zoomRatio?.let { String.format(java.util.Locale.US, "%.2f", it) } ?: "?"
            val summary = "aeMode=$aeMode expUs=$expUs iso=$iso frameDurUs=$frameDurUs tonemap=$tonemapMode awb=$awbMode postRaw=$postRaw nr=$nrMode edge=$edgeMode zoom=$zoomStr"
            if (summary != lastLoggedCaptureSummary) {
                lastLoggedCaptureSummary = summary
                Log.i(TAG, "CaptureResult: $summary")
            }
        }
    }

    fun setViewportSize(width: Int, height: Int) {
        viewportWidth = width
        viewportHeight = height
    }

    @OptIn(ExperimentalCamera2Interop::class)
    suspend fun bind(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        config: CameraConfig = CameraConfig(),
    ) {
        try {
            val appContext = context.applicationContext
            val gyro = gyroTracker ?: GyroMotionTracker(appContext).also { gyroTracker = it }
            gyro.start()

            val cameraProvider = ProcessCameraProvider.getInstance(appContext).await()
            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

            val selectedFpsRange = selectBestFpsRange(
                cameraProvider = cameraProvider,
                cameraSelector = cameraSelector,
                config = config,
            )
            appliedFpsRange = selectedFpsRange
            val effectiveFps = (selectedFpsRange?.upper ?: config.targetFps).coerceAtLeast(30)
            targetFrameDurationNs = 1_000_000_000L / effectiveFps.toLong()
            Log.i(
                TAG,
                "Selected FPS range=$selectedFpsRange effectiveFps=$effectiveFps targetFrameDurationNs=$targetFrameDurationNs",
            )

            calibrateGyroFov(cameraProvider, cameraSelector, gyro)

            val targetAspectRatio = selectPreferredAnalysisAspectRatio(
                cameraProvider = cameraProvider,
                cameraSelector = cameraSelector,
                config = config,
            )
            val aspectStrategy = if (targetAspectRatio != null && abs(targetAspectRatio - 16f / 9f) <= 0.08f) {
                AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
            } else {
                AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
            }

            val previewSelectorBuilder = ResolutionSelector.Builder()
                .setAspectRatioStrategy(aspectStrategy)
            if (targetAspectRatio != null) {
                previewSelectorBuilder.setResolutionFilter { supportedSizes, _ ->
                    val ranked = rankPreviewSizesForAspect(
                        supportedSizes = supportedSizes,
                        targetAspectRatio = targetAspectRatio,
                    )
                    Log.i(
                        TAG,
                        "Preview sizes (${supportedSizes.size}, targetAspect=${"%.3f".format(targetAspectRatio)}) -> ranked top=${ranked.take(4)}",
                    )
                    ranked
                }
            }

            val previewBuilder = Preview.Builder()
                .setResolutionSelector(previewSelectorBuilder.build())
            selectedFpsRange?.let { fpsRange ->
                Camera2Interop.Extender(previewBuilder)
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            }
            val preview = previewBuilder.build().apply {
                this.surfaceProvider = surfaceProvider
            }

            val resolutionSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(aspectStrategy)
                .setResolutionFilter { supportedSizes, _ ->
                    val ranked = rankAnalysisSizes(
                        supportedSizes = supportedSizes,
                        targetShortSidePx = min(config.analysisWidth, config.analysisHeight),
                    )
                    Log.i(
                        TAG,
                        "Analysis YUV sizes (${supportedSizes.size}) -> ranked top=${ranked.take(4)}",
                    )
                    ranked
                }
                .build()

            val analysisBuilder = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_BLOCK_PRODUCER)
                .setImageQueueDepth(6)

            val analysisExtender = Camera2Interop.Extender(analysisBuilder)
                .setSessionCaptureCallback(captureResultCallback)
            selectedFpsRange?.let { fpsRange ->
                analysisExtender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            }
            lastLoggedCaptureSummary = null

            val imageAnalysis = analysisBuilder.build().apply {
                setAnalyzer(
                    analysisExecutor,
                    OpticalFrameAnalyzer(
                        onLuminanceFrame = onLuminanceFrame,
                        onFrameMetrics = { fps, w, h ->
                            _telemetry.update {
                                it.copy(
                                    measuredFps = fps,
                                    analysisResolution = "${w}x${h}",
                                )
                            }
                        },
                        viewportSizeProvider = { viewportWidth to viewportHeight },
                        gyroDeltaProvider = { rot -> gyro.consumeFrameDelta(rot) },
                    ),
                )
            }

            cameraProvider.unbindAll()
            val camera = cameraProvider.bindToLifecycle(
                lifecycleOwner,
                cameraSelector,
                preview,
                imageAnalysis,
            )
            Log.i(
                TAG,
                "Bound streams: preview=${preview.resolutionInfo?.resolution} analysis=${imageAnalysis.resolutionInfo?.resolution}",
            )
            boundCamera = camera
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
                val pts = buildFixedGammaCurvePoints(
                    maxCurvePoints = maxCurvePoints,
                    gamma = MANUAL_TONEMAP_GAMMA,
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

            val zoomStateValue = camera.cameraInfo.zoomState.value
            val minZoom = zoomStateValue?.minZoomRatio ?: 1f
            val maxZoom = zoomStateValue?.maxZoomRatio ?: 1f
            val intZooms = computeAvailableIntegerZooms(
                minZoomRatio = minZoom,
                maxZoomRatio = maxZoom,
                maxCap = CameraConfig.MAX_INTEGER_ZOOM,
            )
            availableIntegerZooms = intZooms
            val initialZoom = nearestIntegerZoom(config.zoomFactor.toFloat(), intZooms)
            currentZoomFactor = initialZoom
            lastConfirmedZoomRatio = initialZoom.toFloat()
            gyro.setZoomRatio(initialZoom.toFloat())
            if (initialZoom > 1 || (zoomStateValue != null && abs(zoomStateValue.zoomRatio - initialZoom.toFloat()) > 0.02f)) {
                camera.cameraControl.setZoomRatio(initialZoom.toFloat())
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                camera.cameraInfo.zoomState.observe(lifecycleOwner) { zs ->
                    if (zs != null && abs(zs.zoomRatio - lastConfirmedZoomRatio) >= 0.02f) {
                        lastConfirmedZoomRatio = zs.zoomRatio
                        _telemetry.update { it.copy(confirmedZoomRatio = zs.zoomRatio) }
                    }
                }
            }
            Log.i(
                TAG,
                "Zoom capabilities: min=$minZoom max=$maxZoom integerZooms=$intZooms initial=${initialZoom}x",
            )

            _telemetry.update {
                it.copy(
                    isBound = true,
                    appliedFpsRange = selectedFpsRange,
                    supports60Fps = selectedFpsRange != null && selectedFpsRange.upper >= 60,
                    supportsHighFps = selectedFpsRange != null && selectedFpsRange.upper > 60,
                    supportsManualExposure = hasManual,
                    manualExposureActive = manualExposureActive,
                    autoExposureRangingActive = manualExposureActive && autoExposureRangingEnabled,
                    currentExposureTimeNs = currentExposureTimeNs,
                    exposureTimeRangeNs = hardwareExpRangeNs,
                    currentIso = currentIso,
                    isoRange = hardwareIsoRange,
                    exposureCompensationRange = evRange,
                    currentExposureCompensationIndex = clampedEv,
                    exposureLocked = manualExposureActive,
                    zoomFactor = initialZoom,
                    availableZoomFactors = intZooms,
                    confirmedZoomRatio = initialZoom.toFloat(),
                    gyroActive = gyro.isHardwareAvailable,
                    errorMessage = null,
                )
            }
        } catch (t: Throwable) {
            _telemetry.update {
                it.copy(
                    isBound = false,
                    errorMessage = t.message ?: "Failed to bind camera",
                )
            }
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun setManualExposureEnabled(enabled: Boolean) {
        val camera = boundCamera ?: return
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
            applyManualSensorOptions(camera)
            _telemetry.update {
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
            applyAutoExposureOptions(camera, evIndex = currentEvIndex, aeLocked = false, startCenterMetering = true)
            _telemetry.update {
                it.copy(
                    manualExposureActive = false,
                    autoExposureRangingActive = false,
                    exposureLocked = false,
                )
            }
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun resetAutoExposureRanging() {
        val camera = boundCamera ?: return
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
        applyManualSensorOptions(camera)
        _telemetry.update {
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
    fun setManualExposureTimeNs(exposureTimeNs: Long) {
        setManualExposure(exposureTimeNs = exposureTimeNs, iso = hardwareIsoRange.lower)
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun setManualExposure(exposureTimeNs: Long, iso: Int) {
        val camera = boundCamera ?: return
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
        applyManualSensorOptions(camera)
        _telemetry.update {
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
    fun setManualExposurePreset(presetIndex: Int) {
        if (!supportsManualSensor) return
        val (expNs, iso) = CameraConfig.resolveManualExposurePreset(
            presetIndex = presetIndex,
            minIso = hardwareIsoRange.lower,
            maxIso = hardwareIsoRange.upper,
            minExpNs = hardwareExpRangeNs.lower,
            maxExpNs = hardwareExpRangeNs.upper,
            targetFrameDurationNs = targetFrameDurationNs,
        )
        setManualExposure(exposureTimeNs = expNs, iso = iso)
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun updateSeekExposureHint(
        framePeakNorm: Float,
        frameMedianNorm: Float,
        allowAdjust: Boolean,
        timestampNs: Long,
    ) {
        val camera = boundCamera ?: return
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
        applyManualSensorOptions(camera)
        Log.i(
            TAG,
            String.format(
                java.util.Locale.US,
                "Auto-ranging manual exposure (seek): step=%d shutterUs=%d iso=%d (peak=%.2f med=%.2f)",
                nextStep,
                nextExpNs / 1_000L,
                nextIso,
                framePeakNorm,
                frameMedianNorm,
            ),
        )
        _telemetry.update {
            it.copy(
                currentExposureTimeNs = nextExpNs,
                currentIso = nextIso,
            )
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun setExposureLocked(locked: Boolean) {
        if (manualExposureActive) return
        if (isAeLocked == locked) return
        val camera = boundCamera ?: return
        isAeLocked = locked
        applyAutoExposureOptions(camera, evIndex = currentEvIndex, aeLocked = locked, startCenterMetering = false)
        _telemetry.update { it.copy(exposureLocked = locked) }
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

    fun setExposureCompensationIndex(index: Int) {
        val camera = boundCamera ?: return
        val exposureState = camera.cameraInfo.exposureState
        if (!exposureState.isExposureCompensationSupported) return
        val clamped = index.coerceIn(
            exposureState.exposureCompensationRange.lower,
            exposureState.exposureCompensationRange.upper,
        )
        currentEvIndex = clamped
        if (!manualExposureActive) {
            applyAutoExposureOptions(camera, evIndex = clamped, aeLocked = isAeLocked, startCenterMetering = false)
        }
        _telemetry.update { it.copy(currentExposureCompensationIndex = clamped) }
    }

    fun setIntegerZoom(zoomFactor: Int): Int {
        val allowed = availableIntegerZooms
        val clamped = nearestIntegerZoom(zoomFactor.toFloat(), allowed)
        currentZoomFactor = clamped
        gyroTracker?.setZoomRatio(clamped.toFloat())
        boundCamera?.cameraControl?.setZoomRatio(clamped.toFloat())
        _telemetry.update { it.copy(zoomFactor = clamped) }
        return clamped
    }

    fun shutdown() {
        setExposureLocked(false)
        gyroTracker?.stop()
        gyroTracker = null
        boundCamera = null
        analysisExecutor.shutdown()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun calibrateGyroFov(
        cameraProvider: ProcessCameraProvider,
        cameraSelector: CameraSelector,
        gyro: GyroMotionTracker,
    ) {
        try {
            val cameraInfo = cameraSelector.filter(cameraProvider.availableCameraInfos).firstOrNull()
                ?: return
            val c2 = Camera2CameraInfo.from(cameraInfo)
            val focalLengths = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val physicalSize = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            if (focalLengths != null && focalLengths.isNotEmpty() && physicalSize != null && focalLengths[0] > 0f) {
                val f = focalLengths[0]
                val longMm = max(physicalSize.width, physicalSize.height)
                val shortMm = min(physicalSize.width, physicalSize.height)
                val fovLong = 2f * atan2(longMm * 0.5f, f)
                val fovShort = 2f * atan2(shortMm * 0.5f, f)
                gyro.setCameraFovRadians(fovLong, fovShort)
            }
        } catch (_: Throwable) {
            // Keep default FOV estimate
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun selectPreferredAnalysisAspectRatio(
        cameraProvider: ProcessCameraProvider,
        cameraSelector: CameraSelector,
        config: CameraConfig,
    ): Float? {
        return try {
            val cameraInfo = cameraSelector.filter(cameraProvider.availableCameraInfos).firstOrNull()
                ?: return null
            val c2Info = Camera2CameraInfo.from(cameraInfo)
            val map = c2Info.getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: return null
            val yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: return null
            val preferred = rankAnalysisSizes(
                supportedSizes = yuvSizes,
                targetShortSidePx = min(config.analysisWidth, config.analysisHeight),
            ).firstOrNull() ?: return null
            val longSide = max(preferred.width, preferred.height).toFloat()
            val shortSide = min(preferred.width, preferred.height).toFloat()
            if (shortSide > 0f) longSide / shortSide else null
        } catch (_: Throwable) {
            null
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun selectBestFpsRange(
        cameraProvider: ProcessCameraProvider,
        cameraSelector: CameraSelector,
        config: CameraConfig,
    ): Range<Int>? {
        val cameraInfo = cameraSelector.filter(cameraProvider.availableCameraInfos).firstOrNull()
            ?: return null
        val c2Info = Camera2CameraInfo.from(cameraInfo)
        val ranges = c2Info
            .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.toList()
            ?: return null

        val chosen = chooseBestFpsRange(
            availableRanges = ranges,
            minTargetFps = config.targetFps,
            preferredMaxFps = config.preferredMaxFps,
            maxStreamFps = null,
        )
        Log.i(TAG, "Hardware AE FPS ranges=$ranges -> chosen=$chosen")
        return chosen
    }

    companion object {
        private const val TAG = "OpticalCamera"

        internal fun chooseBestFpsRange(
            availableRanges: List<Range<Int>>,
            minTargetFps: Int = 60,
            preferredMaxFps: Int = CameraConfig.DEFAULT_PREFERRED_MAX_FPS,
            maxStreamFps: Int? = null,
        ): Range<Int>? {
            val chosen = chooseBestFpsBounds(
                availableRanges = availableRanges.map { it.lower to it.upper },
                minTargetFps = minTargetFps,
                preferredMaxFps = preferredMaxFps,
                maxStreamFps = maxStreamFps,
            ) ?: return null
            return availableRanges.firstOrNull { it.lower == chosen.first && it.upper == chosen.second }
                ?: Range(chosen.first, chosen.second)
        }

        internal fun chooseBestFpsBounds(
            availableRanges: List<Pair<Int, Int>>,
            minTargetFps: Int = 60,
            preferredMaxFps: Int = CameraConfig.DEFAULT_PREFERRED_MAX_FPS,
            maxStreamFps: Int? = null,
        ): Pair<Int, Int>? {
            if (availableRanges.isEmpty()) return null
            val effectiveCap = if (maxStreamFps != null) {
                min(preferredMaxFps, maxStreamFps)
            } else {
                preferredMaxFps
            }

            if (effectiveCap > minTargetFps) {
                availableRanges
                    .filter { (lo, hi) -> lo == hi && hi > minTargetFps && hi <= effectiveCap }
                    .maxByOrNull { (_, hi) -> hi }
                    ?.let { return it }

                availableRanges
                    .filter { (lo, hi) -> lo >= minTargetFps && hi > minTargetFps && hi <= effectiveCap }
                    .maxWithOrNull(compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second })
                    ?.let { return it }
            }

            availableRanges
                .firstOrNull { (lo, hi) -> lo == minTargetFps && hi == minTargetFps }
                ?.let { return it }

            availableRanges
                .filter { (_, hi) -> hi >= minTargetFps && (maxStreamFps == null || hi <= max(maxStreamFps, minTargetFps)) }
                .maxWithOrNull(compareBy<Pair<Int, Int>> { it.first }.thenBy { -it.second })
                ?.let { return it }

            return availableRanges.maxWithOrNull(compareBy<Pair<Int, Int>> { it.second }.thenBy { it.first })
        }

        internal fun rankAnalysisSizes(
            supportedSizes: List<Size>,
            targetShortSidePx: Int = DEFAULT_TARGET_SHORT_SIDE_PX,
            minShortSidePx: Int = MIN_ANALYSIS_SHORT_SIDE_PX,
            maxShortSidePx: Int = MAX_COMPACT_SHORT_SIDE_PX,
            maxLongSidePx: Int = MAX_COMPACT_LONG_SIDE_PX,
        ): List<Size> {
            val rankedPairs = rankAnalysisResolutions(
                supportedSizes = supportedSizes.map { it.width to it.height },
                targetShortSidePx = targetShortSidePx,
                minShortSidePx = minShortSidePx,
                maxShortSidePx = maxShortSidePx,
                maxLongSidePx = maxLongSidePx,
            )
            return rankedPairs.map { (w, h) ->
                supportedSizes.firstOrNull { it.width == w && it.height == h } ?: Size(w, h)
            }
        }

        internal fun rankAnalysisResolutions(
            supportedSizes: List<Pair<Int, Int>>,
            targetShortSidePx: Int = DEFAULT_TARGET_SHORT_SIDE_PX,
            minShortSidePx: Int = MIN_ANALYSIS_SHORT_SIDE_PX,
            maxShortSidePx: Int = MAX_COMPACT_SHORT_SIDE_PX,
            maxLongSidePx: Int = MAX_COMPACT_LONG_SIDE_PX,
        ): List<Pair<Int, Int>> {
            if (supportedSizes.isEmpty()) return emptyList()
            val target = targetShortSidePx.coerceIn(minShortSidePx, maxShortSidePx)

            val compact = ArrayList<Pair<Int, Int>>()
            val larger = ArrayList<Pair<Int, Int>>()
            val tiny = ArrayList<Pair<Int, Int>>()

            for (size in supportedSizes) {
                val shortSide = min(size.first, size.second)
                val longSide = max(size.first, size.second)
                when {
                    shortSide in minShortSidePx..maxShortSidePx && longSide <= maxLongSidePx -> compact.add(size)
                    shortSide >= minShortSidePx -> larger.add(size)
                    else -> tiny.add(size)
                }
            }

            compact.sortWith(
                compareBy<Pair<Int, Int>> { abs(min(it.first, it.second) - target) }
                    .thenBy { it.first.toLong() * it.second.toLong() },
            )
            larger.sortBy { it.first.toLong() * it.second.toLong() }
            tiny.sortByDescending { it.first.toLong() * it.second.toLong() }

            return compact + larger + tiny
        }

        internal fun rankPreviewSizesForAspect(
            supportedSizes: List<Size>,
            targetAspectRatio: Float,
            preferredShortSidePx: Int = PREFERRED_PREVIEW_SHORT_SIDE_PX,
        ): List<Size> {
            val rankedPairs = rankPreviewResolutionsForAspect(
                supportedSizes = supportedSizes.map { it.width to it.height },
                targetAspectRatio = targetAspectRatio,
                preferredShortSidePx = preferredShortSidePx,
            )
            return rankedPairs.map { (w, h) ->
                supportedSizes.firstOrNull { it.width == w && it.height == h } ?: Size(w, h)
            }
        }

        internal fun rankPreviewResolutionsForAspect(
            supportedSizes: List<Pair<Int, Int>>,
            targetAspectRatio: Float,
            preferredShortSidePx: Int = PREFERRED_PREVIEW_SHORT_SIDE_PX,
        ): List<Pair<Int, Int>> {
            if (supportedSizes.isEmpty()) return emptyList()

            fun aspectDelta(size: Pair<Int, Int>): Float {
                val longSide = max(size.first, size.second).toFloat()
                val shortSide = min(size.first, size.second).coerceAtLeast(1).toFloat()
                return abs((longSide / shortSide) - targetAspectRatio)
            }

            val sameAspectPreferred = ArrayList<Pair<Int, Int>>()
            val sameAspectOther = ArrayList<Pair<Int, Int>>()
            val otherAspect = ArrayList<Pair<Int, Int>>()

            for (size in supportedSizes) {
                val shortSide = min(size.first, size.second)
                if (aspectDelta(size) <= PREVIEW_ASPECT_TOLERANCE) {
                    if (shortSide in MIN_PREFERRED_PREVIEW_SHORT_SIDE_PX..preferredShortSidePx) {
                        sameAspectPreferred.add(size)
                    } else {
                        sameAspectOther.add(size)
                    }
                } else {
                    otherAspect.add(size)
                }
            }

            sameAspectPreferred.sortBy { abs(min(it.first, it.second) - preferredShortSidePx) }
            sameAspectOther.sortBy { abs(min(it.first, it.second) - preferredShortSidePx) }
            otherAspect.sortWith(
                compareBy<Pair<Int, Int>> { aspectDelta(it) }
                    .thenBy { abs(min(it.first, it.second) - preferredShortSidePx) },
            )
            return sameAspectPreferred + sameAspectOther + otherAspect
        }

        internal fun buildFixedGammaCurvePoints(
            maxCurvePoints: Int,
            gamma: Float = MANUAL_TONEMAP_GAMMA,
            preferredPoints: Int = DEFAULT_TONEMAP_CURVE_POINTS,
        ): FloatArray {
            val pointCount = when {
                maxCurvePoints >= 2 -> min(preferredPoints, maxCurvePoints).coerceAtLeast(2)
                else -> 2
            }
            val pts = FloatArray(pointCount * 2)
            val denom = (pointCount - 1).toFloat()
            for (i in 0 until pointCount) {
                val x = i / denom
                val y = when (i) {
                    0 -> 0f
                    pointCount - 1 -> 1f
                    else -> Math.pow(x.toDouble(), gamma.toDouble()).toFloat().coerceIn(0f, 1f)
                }
                pts[i * 2] = x
                pts[i * 2 + 1] = y
            }
            return pts
        }

        fun computeAvailableIntegerZooms(
            minZoomRatio: Float,
            maxZoomRatio: Float,
            maxCap: Int = CameraConfig.MAX_INTEGER_ZOOM,
        ): List<Int> {
            val lo = max(1, ceil(minZoomRatio - 1e-3f).toInt())
            val hi = min(maxCap, floor(maxZoomRatio + 1e-3f).toInt())
            if (hi < lo) return listOf(CameraConfig.DEFAULT_ZOOM_FACTOR)
            return (lo..hi).toList()
        }

        fun nearestIntegerZoom(
            continuousZoom: Float,
            availableZooms: List<Int>,
        ): Int {
            if (availableZooms.isEmpty()) return CameraConfig.DEFAULT_ZOOM_FACTOR
            val rounded = continuousZoom.roundToInt()
            var best = availableZooms.first()
            var bestDist = abs(best - continuousZoom)
            for (z in availableZooms) {
                val dist = abs(z - continuousZoom)
                if (dist < bestDist - 1e-4f || (abs(dist - bestDist) <= 1e-4f && z == rounded)) {
                    best = z
                    bestDist = dist
                }
            }
            return best
        }

        internal data class ManualExposureStep(
            val shutterUs: Long,
            val isoMultiplier: Int,
            val minIsoFloor: Int = 0,
        )

        internal val AUTO_EXPOSURE_LADDER: List<ManualExposureStep> = listOf(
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

        internal const val DEFAULT_AUTO_EXPOSURE_STEP_INDEX = 1

        internal fun resolveExposureStep(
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

        internal fun chooseNextAutoExposureStep(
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

        private const val MANUAL_TONEMAP_GAMMA = 1.0f
        private const val DEFAULT_TONEMAP_CURVE_POINTS = 17
        private const val DEFAULT_TARGET_SHORT_SIDE_PX = 360
        private const val MIN_ANALYSIS_SHORT_SIDE_PX = 240
        private const val MAX_COMPACT_SHORT_SIDE_PX = 480
        private const val MAX_COMPACT_LONG_SIDE_PX = 800
        private const val MIN_PREFERRED_PREVIEW_SHORT_SIDE_PX = 720
        private const val PREFERRED_PREVIEW_SHORT_SIDE_PX = 1080
        private const val PREVIEW_ASPECT_TOLERANCE = 0.025f
    }
}
