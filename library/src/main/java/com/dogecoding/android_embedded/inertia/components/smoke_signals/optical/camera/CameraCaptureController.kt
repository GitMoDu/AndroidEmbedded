package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.camera

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.concurrent.futures.await
import androidx.lifecycle.LifecycleOwner
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.LuminanceFrame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min

/**
 * Manages high-FPS (`>= 60 fps`, up to `120+ fps`) dampened CameraX optical capture (`Preview` +
 * `YUV_420_888` `ImageAnalysis`) with `minFrameDuration`-aware low-resolution stream ranking.
 *
 * Strictly enforces `>= config.minRequiredFps` (60 fps) both before binding (AE FPS range and
 * `YUV_420_888` stream frame duration) and via a runtime sustained low-FPS / stall guard so
 * 30 fps or stuttering capture is never silently allowed for the 40 Hz optical clock.
 */
class CameraCaptureController(
    private val onLuminanceFrame: (LuminanceFrame) -> Unit,
) {
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Inertia-OpticalAnalysis").apply {
            priority = Thread.MAX_PRIORITY
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private val _telemetry = MutableStateFlow(CameraTelemetry())
    val telemetry: StateFlow<CameraTelemetry> = _telemetry.asStateFlow()

    private val exposureController = CameraExposureController(_telemetry)
    private val lowFpsGuard = LowFpsGuard()

    private var activeCameraProvider: ProcessCameraProvider? = null
    private var boundCamera: Camera? = null
    private var gyroTracker: GyroMotionTracker? = null

    @Volatile
    private var activeMinRequiredFps: Int = CameraConfig.DEFAULT_MIN_REQUIRED_FPS

    @Volatile
    private var fpsGuardPaused: Boolean = false

    @Volatile
    private var viewportWidth: Int = 0

    @Volatile
    private var viewportHeight: Int = 0

    @Volatile
    private var currentZoomFactor: Int = CameraConfig.DEFAULT_ZOOM_FACTOR

    @Volatile
    private var availableIntegerZooms: List<Int> = listOf(CameraConfig.DEFAULT_ZOOM_FACTOR)

    @Volatile
    private var lastConfirmedZoomRatio: Float = 1f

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
            val zoomStr = zoomRatio?.let { String.format(Locale.US, "%.2f", it) } ?: "?"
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

    fun setFpsGuardPaused(paused: Boolean) {
        fpsGuardPaused = paused
        if (!paused) {
            lowFpsGuard.reset()
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    suspend fun bind(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        config: CameraConfig = CameraConfig(),
    ) {
        try {
            stopActiveCapture()
            lowFpsGuard.reset()
            activeMinRequiredFps = config.minRequiredFps

            val appContext = context.applicationContext
            val gyro = gyroTracker ?: GyroMotionTracker(appContext).also { gyroTracker = it }
            gyro.start()

            val cameraProvider = ProcessCameraProvider.getInstance(appContext).await()
            activeCameraProvider = cameraProvider
            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

            val selectedFpsRange = CameraStreamSelector.selectBestFpsRange(
                cameraProvider = cameraProvider,
                cameraSelector = cameraSelector,
                config = config,
            )
            val normalMaxFps = selectedFpsRange?.upper ?: 0
            val minRequiredFps = config.minRequiredFps
            val streamMap = CameraStreamSelector.getNormalCameraStreamMap(cameraProvider, cameraSelector)
            val yuvSupportsRequiredFps = CameraStreamSelector.hasYuvSizeSupportingFps(
                streamMap = streamMap,
                requiredFps = minRequiredFps,
            )

            if (normalMaxFps >= minRequiredFps && selectedFpsRange != null && yuvSupportsRequiredFps) {
                bindNormalCameraX(
                    cameraProvider = cameraProvider,
                    cameraSelector = cameraSelector,
                    lifecycleOwner = lifecycleOwner,
                    surfaceProvider = surfaceProvider,
                    gyro = gyro,
                    config = config,
                    selectedFpsRange = selectedFpsRange,
                    streamMap = streamMap,
                )
                return
            }

            cameraProvider.unbindAll()
            boundCamera = null
            val reason = if (normalMaxFps >= minRequiredFps && !yuvSupportsRequiredFps) {
                "This camera does not expose any YUV analysis stream capable of $minRequiredFps fps (required for the 40 Hz SmokeSignals Optical clock)."
            } else {
                buildUnsupportedFpsMessage(
                    minRequiredFps = minRequiredFps,
                    maxDetectedFps = normalMaxFps,
                )
            }
            Log.w(TAG, "Refusing to start scanner: $reason")
            _telemetry.update {
                it.copy(
                    isBound = false,
                    appliedFpsRange = selectedFpsRange,
                    supports60Fps = false,
                    supportsHighFps = false,
                    unsupportedFps = true,
                    maxSupportedFps = normalMaxFps,
                    errorMessage = reason,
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
    private fun bindNormalCameraX(
        cameraProvider: ProcessCameraProvider,
        cameraSelector: CameraSelector,
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        gyro: GyroMotionTracker,
        config: CameraConfig,
        selectedFpsRange: Range<Int>,
        streamMap: android.hardware.camera2.params.StreamConfigurationMap?,
    ) {
        val effectiveFps = selectedFpsRange.upper.coerceAtLeast(config.minRequiredFps)
        val targetFrameDurationNs = 1_000_000_000L / effectiveFps.toLong()
        Log.i(
            TAG,
            "Binding normal CameraX: FPS range=$selectedFpsRange effectiveFps=$effectiveFps targetFrameDurationNs=$targetFrameDurationNs",
        )

        CameraStreamSelector.calibrateGyroFov(cameraProvider, cameraSelector, gyro)
        val previewDurationProvider = CameraStreamSelector.previewMinFrameDurationProvider(streamMap)
        val yuvDurationProvider = CameraStreamSelector.yuvMinFrameDurationProvider(streamMap)

        val targetAspectRatio = CameraStreamSelector.selectPreferredAnalysisAspectRatio(
            cameraProvider = cameraProvider,
            cameraSelector = cameraSelector,
            config = config,
            targetFps = effectiveFps,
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
                val ranked = CameraStreamSelector.rankPreviewSizesForAspect(
                    supportedSizes = supportedSizes,
                    targetAspectRatio = targetAspectRatio,
                    minFrameDurationProvider = previewDurationProvider,
                    requiredFps = effectiveFps,
                )
                Log.i(
                    TAG,
                    "Preview sizes (${supportedSizes.size}, targetAspect=${"%.3f".format(targetAspectRatio)}, reqFps=$effectiveFps) -> ranked top=${ranked.take(4)}",
                )
                ranked
            }
        }

        val previewBuilder = Preview.Builder()
            .setResolutionSelector(previewSelectorBuilder.build())
        Camera2Interop.Extender(previewBuilder)
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, selectedFpsRange)
        val preview = previewBuilder.build().apply {
            this.surfaceProvider = surfaceProvider
        }

        val resolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspectStrategy)
            .setResolutionFilter { supportedSizes, _ ->
                val ranked = CameraStreamSelector.rankAnalysisSizes(
                    supportedSizes = supportedSizes,
                    targetShortSidePx = min(config.analysisWidth, config.analysisHeight),
                    minFrameDurationProvider = yuvDurationProvider,
                    requiredFps = effectiveFps,
                )
                Log.i(
                    TAG,
                    "Analysis YUV sizes (${supportedSizes.size}, reqFps=$effectiveFps) -> ranked top=${ranked.take(4)}",
                )
                ranked
            }
            .build()

        val analysisBuilder = ImageAnalysis.Builder()
            .setResolutionSelector(resolutionSelector)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_BLOCK_PRODUCER)
            .setImageQueueDepth(6)

        Camera2Interop.Extender(analysisBuilder)
            .setSessionCaptureCallback(captureResultCallback)
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, selectedFpsRange)
        lastLoggedCaptureSummary = null

        val imageAnalysis = analysisBuilder.build().apply {
            setAnalyzer(
                analysisExecutor,
                OpticalFrameAnalyzer(
                    onLuminanceFrame = onLuminanceFrame,
                    onFrameMetrics = { fps, w, h, maxFrameDtNs ->
                        handleMeasuredFrameMetrics(fps, w, h, System.nanoTime(), maxFrameDtNs)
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

        val exposureInit = exposureController.initializeForBoundCamera(
            camera = camera,
            config = config,
            selectedFpsRange = selectedFpsRange,
            targetFrameDurationNs = targetFrameDurationNs,
        )

        val zoomStateValue = camera.cameraInfo.zoomState.value
        val minZoom = zoomStateValue?.minZoomRatio ?: 1f
        val maxZoom = zoomStateValue?.maxZoomRatio ?: 1f
        val intZooms = CameraStreamSelector.computeAvailableIntegerZooms(
            minZoomRatio = minZoom,
            maxZoomRatio = maxZoom,
            maxCap = CameraConfig.MAX_INTEGER_ZOOM,
        )
        availableIntegerZooms = intZooms
        val initialZoom = CameraStreamSelector.nearestIntegerZoom(config.zoomFactor.toFloat(), intZooms)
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
                supports60Fps = selectedFpsRange.upper >= 60,
                supportsHighFps = selectedFpsRange.upper > 60,
                unsupportedFps = false,
                maxSupportedFps = selectedFpsRange.upper,
                supportsManualExposure = exposureInit.supportsManualExposure,
                manualExposureActive = exposureInit.manualExposureActive,
                autoExposureRangingActive = exposureInit.autoExposureRangingActive,
                currentExposureTimeNs = exposureInit.currentExposureTimeNs,
                exposureTimeRangeNs = exposureInit.exposureTimeRangeNs,
                currentIso = exposureInit.currentIso,
                isoRange = exposureInit.isoRange,
                exposureCompensationRange = exposureInit.exposureCompensationRange,
                currentExposureCompensationIndex = exposureInit.currentExposureCompensationIndex,
                exposureLocked = exposureInit.manualExposureActive,
                zoomFactor = initialZoom,
                availableZoomFactors = intZooms,
                confirmedZoomRatio = initialZoom.toFloat(),
                gyroActive = gyro.isHardwareAvailable,
                errorMessage = null,
            )
        }
    }

    private var lastLoggedMeasuredFps: Float = -1f
    private var lastLoggedMeasuredFpsNs: Long = 0L

    private fun handleMeasuredFrameMetrics(
        fps: Float,
        width: Int,
        height: Int,
        timestampNs: Long,
        maxFrameDtNs: Long,
    ) {
        if (lastLoggedMeasuredFps < 0f ||
            abs(fps - lastLoggedMeasuredFps) >= 10f ||
            timestampNs - lastLoggedMeasuredFpsNs >= 15_000_000_000L
        ) {
            lastLoggedMeasuredFps = fps
            lastLoggedMeasuredFpsNs = timestampNs
            Log.i(
                TAG,
                String.format(
                    Locale.US,
                    "Measured capture rate: %.1f fps (%dx%d, maxDt=%.1fms)",
                    fps,
                    width,
                    height,
                    maxFrameDtNs / 1_000_000f,
                ),
            )
        }
        _telemetry.update {
            it.copy(
                measuredFps = fps,
                analysisResolution = "${width}x${height}",
            )
        }
        if (fpsGuardPaused || activeMinRequiredFps < CameraConfig.DEFAULT_MIN_REQUIRED_FPS) return
        if (lowFpsGuard.recordSample(fps, timestampNs, maxFrameDtNs)) {
            val reason = if (fps < CameraConfig.MIN_USABLE_MEASURED_FPS) {
                String.format(
                    Locale.US,
                    "Camera capture dropped to %.1f fps (≥ %d fps required for the 40 Hz SmokeSignals Optical clock).",
                    fps,
                    activeMinRequiredFps,
                )
            } else {
                String.format(
                    Locale.US,
                    "Camera capture is dropping frames (%.1f fps, %.0f ms gaps — smooth ≥ %d fps required for the 40 Hz SmokeSignals Optical clock).",
                    fps,
                    maxFrameDtNs / 1_000_000f,
                    activeMinRequiredFps,
                )
            }
            Log.w(TAG, "Runtime low-FPS guard tripped: $reason")
            mainHandler.post {
                stopActiveCapture()
                _telemetry.update {
                    it.copy(
                        isBound = false,
                        measuredFps = fps,
                        supports60Fps = false,
                        unsupportedFps = true,
                        errorMessage = reason,
                    )
                }
            }
        }
    }

    private fun stopActiveCapture() {
        lastLoggedMeasuredFps = -1f
        lastLoggedMeasuredFpsNs = 0L
        boundCamera = null
        try {
            activeCameraProvider?.unbindAll()
        } catch (_: Throwable) {
        }
    }

    fun setManualExposureEnabled(enabled: Boolean) {
        exposureController.setManualExposureEnabled(boundCamera, enabled)
    }

    fun resetAutoExposureRanging() {
        exposureController.resetAutoExposureRanging(boundCamera)
    }

    fun setManualExposureTimeNs(exposureTimeNs: Long) {
        exposureController.setManualExposureTimeNs(boundCamera, exposureTimeNs)
    }

    fun setManualExposure(exposureTimeNs: Long, iso: Int) {
        exposureController.setManualExposure(boundCamera, exposureTimeNs, iso)
    }

    fun setManualExposurePreset(presetIndex: Int) {
        exposureController.setManualExposurePreset(boundCamera, presetIndex)
    }

    fun updateSeekExposureHint(
        framePeakNorm: Float,
        frameMedianNorm: Float,
        allowAdjust: Boolean,
        timestampNs: Long,
    ) {
        exposureController.updateSeekExposureHint(
            camera = boundCamera,
            framePeakNorm = framePeakNorm,
            frameMedianNorm = frameMedianNorm,
            allowAdjust = allowAdjust,
            timestampNs = timestampNs,
        )
    }

    fun setExposureLocked(locked: Boolean) {
        exposureController.setExposureLocked(boundCamera, locked)
    }

    fun setExposureCompensationIndex(index: Int) {
        exposureController.setExposureCompensationIndex(boundCamera, index)
    }

    fun setIntegerZoom(zoomFactor: Int): Int {
        val allowed = availableIntegerZooms
        val clamped = CameraStreamSelector.nearestIntegerZoom(zoomFactor.toFloat(), allowed)
        currentZoomFactor = clamped
        gyroTracker?.setZoomRatio(clamped.toFloat())
        boundCamera?.cameraControl?.setZoomRatio(clamped.toFloat())
        _telemetry.update { it.copy(zoomFactor = clamped) }
        return clamped
    }

    fun shutdown() {
        setExposureLocked(false)
        stopActiveCapture()
        activeCameraProvider = null
        gyroTracker?.stop()
        gyroTracker = null
        analysisExecutor.shutdown()
    }

    companion object {
        private const val TAG = "OpticalCamera"

        internal const val DEFAULT_AUTO_EXPOSURE_STEP_INDEX =
            CameraExposureController.DEFAULT_AUTO_EXPOSURE_STEP_INDEX

        internal fun buildUnsupportedFpsMessage(
            minRequiredFps: Int,
            maxDetectedFps: Int,
        ): String = if (maxDetectedFps > 0) {
            "This camera only reports up to $maxDetectedFps fps, but at least $minRequiredFps fps is required to decode the 40 Hz SmokeSignals Optical clock."
        } else {
            "No rear camera capable of at least $minRequiredFps fps was found (required for the 40 Hz SmokeSignals Optical clock)."
        }

        internal fun supportsFrameRate(minFrameDurationNs: Long, requiredFps: Int): Boolean =
            CameraStreamSelector.supportsFrameRate(minFrameDurationNs, requiredFps)

        internal fun chooseBestFpsRange(
            availableRanges: List<Range<Int>>,
            minTargetFps: Int = 60,
            preferredMaxFps: Int = CameraConfig.DEFAULT_PREFERRED_MAX_FPS,
            maxStreamFps: Int? = null,
        ): Range<Int>? = CameraStreamSelector.chooseBestFpsRange(
            availableRanges = availableRanges,
            minTargetFps = minTargetFps,
            preferredMaxFps = preferredMaxFps,
            maxStreamFps = maxStreamFps,
        )

        internal fun chooseBestFpsBounds(
            availableRanges: List<Pair<Int, Int>>,
            minTargetFps: Int = 60,
            preferredMaxFps: Int = CameraConfig.DEFAULT_PREFERRED_MAX_FPS,
            maxStreamFps: Int? = null,
        ): Pair<Int, Int>? = CameraStreamSelector.chooseBestFpsBounds(
            availableRanges = availableRanges,
            minTargetFps = minTargetFps,
            preferredMaxFps = preferredMaxFps,
            maxStreamFps = maxStreamFps,
        )

        internal fun rankAnalysisSizes(
            supportedSizes: List<Size>,
            targetShortSidePx: Int = CameraStreamSelector.DEFAULT_TARGET_SHORT_SIDE_PX,
            minShortSidePx: Int = CameraStreamSelector.MIN_ANALYSIS_SHORT_SIDE_PX,
            maxShortSidePx: Int = CameraStreamSelector.MAX_COMPACT_SHORT_SIDE_PX,
            maxLongSidePx: Int = CameraStreamSelector.MAX_COMPACT_LONG_SIDE_PX,
        ): List<Size> = CameraStreamSelector.rankAnalysisSizes(
            supportedSizes = supportedSizes,
            targetShortSidePx = targetShortSidePx,
            minShortSidePx = minShortSidePx,
            maxShortSidePx = maxShortSidePx,
            maxLongSidePx = maxLongSidePx,
        )

        internal fun rankAnalysisResolutions(
            supportedSizes: List<Pair<Int, Int>>,
            targetShortSidePx: Int = CameraStreamSelector.DEFAULT_TARGET_SHORT_SIDE_PX,
            minShortSidePx: Int = CameraStreamSelector.MIN_ANALYSIS_SHORT_SIDE_PX,
            maxShortSidePx: Int = CameraStreamSelector.MAX_COMPACT_SHORT_SIDE_PX,
            maxLongSidePx: Int = CameraStreamSelector.MAX_COMPACT_LONG_SIDE_PX,
        ): List<Pair<Int, Int>> = CameraStreamSelector.rankAnalysisResolutions(
            supportedSizes = supportedSizes,
            targetShortSidePx = targetShortSidePx,
            minShortSidePx = minShortSidePx,
            maxShortSidePx = maxShortSidePx,
            maxLongSidePx = maxLongSidePx,
        )

        internal fun rankPreviewSizesForAspect(
            supportedSizes: List<Size>,
            targetAspectRatio: Float,
            preferredShortSidePx: Int = CameraStreamSelector.PREFERRED_PREVIEW_SHORT_SIDE_PX,
        ): List<Size> = CameraStreamSelector.rankPreviewSizesForAspect(
            supportedSizes = supportedSizes,
            targetAspectRatio = targetAspectRatio,
            preferredShortSidePx = preferredShortSidePx,
        )

        internal fun rankPreviewResolutionsForAspect(
            supportedSizes: List<Pair<Int, Int>>,
            targetAspectRatio: Float,
            preferredShortSidePx: Int = CameraStreamSelector.PREFERRED_PREVIEW_SHORT_SIDE_PX,
        ): List<Pair<Int, Int>> = CameraStreamSelector.rankPreviewResolutionsForAspect(
            supportedSizes = supportedSizes,
            targetAspectRatio = targetAspectRatio,
            preferredShortSidePx = preferredShortSidePx,
        )

        internal fun buildFixedGammaCurvePoints(
            maxCurvePoints: Int,
            gamma: Float = CameraStreamSelector.MANUAL_TONEMAP_GAMMA,
            preferredPoints: Int = CameraStreamSelector.DEFAULT_TONEMAP_CURVE_POINTS,
        ): FloatArray = CameraStreamSelector.buildFixedGammaCurvePoints(
            maxCurvePoints = maxCurvePoints,
            gamma = gamma,
            preferredPoints = preferredPoints,
        )

        fun computeAvailableIntegerZooms(
            minZoomRatio: Float,
            maxZoomRatio: Float,
            maxCap: Int = CameraConfig.MAX_INTEGER_ZOOM,
        ): List<Int> = CameraStreamSelector.computeAvailableIntegerZooms(
            minZoomRatio = minZoomRatio,
            maxZoomRatio = maxZoomRatio,
            maxCap = maxCap,
        )

        fun nearestIntegerZoom(
            continuousZoom: Float,
            availableZooms: List<Int>,
        ): Int = CameraStreamSelector.nearestIntegerZoom(
            continuousZoom = continuousZoom,
            availableZooms = availableZooms,
        )

        internal fun resolveExposureStep(
            stepIndex: Int,
            minIso: Int,
            maxIso: Int,
            minExpNs: Long,
            maxExpNs: Long,
            targetFrameDurationNs: Long,
        ): Pair<Long, Int> = CameraExposureController.resolveExposureStep(
            stepIndex = stepIndex,
            minIso = minIso,
            maxIso = maxIso,
            minExpNs = minExpNs,
            maxExpNs = maxExpNs,
            targetFrameDurationNs = targetFrameDurationNs,
        )

        internal fun chooseNextAutoExposureStep(
            currentIndex: Int,
            framePeakNorm: Float,
            frameMedianNorm: Float,
            ladderSize: Int = CameraExposureController.AUTO_EXPOSURE_LADDER.size,
        ): Int = CameraExposureController.chooseNextAutoExposureStep(
            currentIndex = currentIndex,
            framePeakNorm = framePeakNorm,
            frameMedianNorm = frameMedianNorm,
            ladderSize = ladderSize,
        )
    }
}
