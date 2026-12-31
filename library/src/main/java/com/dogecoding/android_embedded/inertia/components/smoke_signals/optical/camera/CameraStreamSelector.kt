package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.camera

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Runtime guard that detects cameras claiming `>= 60 fps` in static characteristics while
 * actually throttling output below [minUsableFps] or repeatedly stalling with frame gaps above
 * [maxUsableFrameDtNs] for a sustained window.
 */
internal class LowFpsGuard(
    private val minUsableFps: Float = CameraConfig.MIN_USABLE_MEASURED_FPS,
    private val maxUsableFrameDtNs: Long = CameraConfig.MAX_USABLE_FRAME_DT_NS,
    private val warmupNs: Long = DEFAULT_WARMUP_NS,
    private val sustainedLowNs: Long = DEFAULT_SUSTAINED_LOW_NS,
    private val maxSampleGapNs: Long = DEFAULT_MAX_SAMPLE_GAP_NS,
) {
    private var startNs: Long = 0L
    private var lastSampleTsNs: Long = 0L
    private var lowStreakStartNs: Long = 0L
    private var tripped: Boolean = false

    fun reset() {
        startNs = 0L
        lastSampleTsNs = 0L
        lowStreakStartNs = 0L
        tripped = false
    }

    /**
     * Records a new [measuredFps] reading (and optional worst frame-to-frame interval
     * [maxFrameDtNs] within the window) at monotonic [timestampNs].
     * Returns `true` on the transition where sustained degraded capture is confirmed (and stays
     * `true` until [reset]). Large gaps between samples (e.g. lifecycle pause/resume) reset the
     * warmup window so returning from background never triggers a false positive.
     */
    fun recordSample(
        measuredFps: Float,
        timestampNs: Long,
        maxFrameDtNs: Long = 0L,
    ): Boolean {
        if (tripped) return true
        if (measuredFps <= 0f) return false
        if (startNs == 0L ||
            (lastSampleTsNs > 0L && (timestampNs < lastSampleTsNs || timestampNs - lastSampleTsNs > maxSampleGapNs))
        ) {
            startNs = timestampNs
            lastSampleTsNs = timestampNs
            lowStreakStartNs = 0L
            return false
        }
        lastSampleTsNs = timestampNs
        if (timestampNs - startNs < warmupNs) {
            lowStreakStartNs = 0L
            return false
        }
        val degraded = measuredFps < minUsableFps ||
            (maxUsableFrameDtNs > 0L && maxFrameDtNs > maxUsableFrameDtNs)
        if (degraded) {
            if (lowStreakStartNs == 0L) {
                lowStreakStartNs = timestampNs
            } else if (timestampNs - lowStreakStartNs >= sustainedLowNs) {
                tripped = true
                return true
            }
        } else {
            lowStreakStartNs = 0L
        }
        return false
    }

    companion object {
        const val DEFAULT_WARMUP_NS: Long = 2_000_000_000L
        const val DEFAULT_SUSTAINED_LOW_NS: Long = 2_500_000_000L
        const val DEFAULT_MAX_SAMPLE_GAP_NS: Long = 2_000_000_000L
    }
}

/**
 * Stateless Camera2 / CameraX stream selection helpers: FPS selection, `minFrameDuration`-aware
 * analysis & preview resolution ranking, fixed gamma tonemap curve generation, integer zoom
 * snapping, and gyro FOV calibration from lens/sensor characteristics.
 */
internal object CameraStreamSelector {
    private const val TAG = "OpticalCamera"

    const val MANUAL_TONEMAP_GAMMA = 1.0f
    const val DEFAULT_TONEMAP_CURVE_POINTS = 17
    const val DEFAULT_TARGET_SHORT_SIDE_PX = 360
    const val MIN_ANALYSIS_SHORT_SIDE_PX = 240
    const val MAX_COMPACT_SHORT_SIDE_PX = 480
    const val MAX_COMPACT_LONG_SIDE_PX = 800
    const val MIN_PREFERRED_PREVIEW_SHORT_SIDE_PX = 720
    const val PREFERRED_PREVIEW_SHORT_SIDE_PX = 1080
    const val PREVIEW_ASPECT_TOLERANCE = 0.025f
    private const val FRAME_DURATION_TOLERANCE_NUM = 106L
    private const val FRAME_DURATION_TOLERANCE_DEN = 100L

    @OptIn(ExperimentalCamera2Interop::class)
    fun calibrateGyroFov(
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

    /**
     * Returns `true` when [streamMap] exposes at least one `YUV_420_888` size whose
     * `minFrameDuration` can sustain [requiredFps] (or when [streamMap] / durations are
     * unspecified by the HAL).
     */
    fun hasYuvSizeSupportingFps(
        streamMap: android.hardware.camera2.params.StreamConfigurationMap?,
        requiredFps: Int,
    ): Boolean {
        if (streamMap == null || requiredFps <= 0) return true
        val sizes = try {
            streamMap.getOutputSizes(ImageFormat.YUV_420_888)
        } catch (_: Throwable) {
            null
        } ?: return true
        if (sizes.isEmpty()) return false
        for (size in sizes) {
            val minDur = try {
                streamMap.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size)
            } catch (_: Throwable) {
                0L
            }
            if (supportsFrameRate(minDur, requiredFps)) return true
        }
        return false
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun selectPreferredAnalysisAspectRatio(
        cameraProvider: ProcessCameraProvider,
        cameraSelector: CameraSelector,
        config: CameraConfig,
        targetFps: Int = config.minRequiredFps,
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
                minFrameDurationProvider = { size ->
                    try {
                        map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size)
                    } catch (_: Throwable) {
                        0L
                    }
                },
                requiredFps = targetFps,
            ).firstOrNull() ?: return null
            val longSide = max(preferred.width, preferred.height).toFloat()
            val shortSide = min(preferred.width, preferred.height).toFloat()
            if (shortSide > 0f) longSide / shortSide else null
        } catch (_: Throwable) {
            null
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun getNormalCameraStreamMap(
        cameraProvider: ProcessCameraProvider,
        cameraSelector: CameraSelector,
    ): android.hardware.camera2.params.StreamConfigurationMap? {
        return try {
            val cameraInfo = cameraSelector.filter(cameraProvider.availableCameraInfos).firstOrNull()
                ?: return null
            Camera2CameraInfo.from(cameraInfo)
                .getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        } catch (_: Throwable) {
            null
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun selectBestFpsRange(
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

    fun chooseBestFpsRange(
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

    fun chooseBestFpsBounds(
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

    /**
     * Returns `true` when [minFrameDurationNs] (0 if unspecified by HAL) can sustain [requiredFps]
     * (within a 6% rounding tolerance, e.g. `16.67 ms` -> `<= 17.67 ms` for 60 fps).
     */
    fun supportsFrameRate(minFrameDurationNs: Long, requiredFps: Int): Boolean {
        if (minFrameDurationNs <= 0L || requiredFps <= 0) return true
        val maxAllowedNs = (1_000_000_000L * FRAME_DURATION_TOLERANCE_NUM) /
            (requiredFps.toLong() * FRAME_DURATION_TOLERANCE_DEN)
        return minFrameDurationNs <= maxAllowedNs
    }

    fun rankAnalysisSizes(
        supportedSizes: List<Size>,
        targetShortSidePx: Int = DEFAULT_TARGET_SHORT_SIDE_PX,
        minShortSidePx: Int = MIN_ANALYSIS_SHORT_SIDE_PX,
        maxShortSidePx: Int = MAX_COMPACT_SHORT_SIDE_PX,
        maxLongSidePx: Int = MAX_COMPACT_LONG_SIDE_PX,
        minFrameDurationProvider: ((Size) -> Long)? = null,
        requiredFps: Int = 0,
    ): List<Size> {
        val (fastSizes, slowSizes) = partitionByFrameRate(
            sizes = supportedSizes,
            minFrameDurationProvider = minFrameDurationProvider,
            requiredFps = requiredFps,
        )
        fun rankList(list: List<Size>): List<Size> {
            val rankedPairs = rankAnalysisResolutions(
                supportedSizes = list.map { it.width to it.height },
                targetShortSidePx = targetShortSidePx,
                minShortSidePx = minShortSidePx,
                maxShortSidePx = maxShortSidePx,
                maxLongSidePx = maxLongSidePx,
            )
            return rankedPairs.map { (w, h) ->
                list.firstOrNull { it.width == w && it.height == h } ?: Size(w, h)
            }
        }
        return rankList(fastSizes) + rankList(slowSizes)
    }

    fun rankAnalysisResolutions(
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

    fun rankPreviewSizesForAspect(
        supportedSizes: List<Size>,
        targetAspectRatio: Float,
        preferredShortSidePx: Int = PREFERRED_PREVIEW_SHORT_SIDE_PX,
        minFrameDurationProvider: ((Size) -> Long)? = null,
        requiredFps: Int = 0,
    ): List<Size> {
        val (fastSizes, slowSizes) = partitionByFrameRate(
            sizes = supportedSizes,
            minFrameDurationProvider = minFrameDurationProvider,
            requiredFps = requiredFps,
        )
        fun rankList(list: List<Size>): List<Size> {
            val rankedPairs = rankPreviewResolutionsForAspect(
                supportedSizes = list.map { it.width to it.height },
                targetAspectRatio = targetAspectRatio,
                preferredShortSidePx = preferredShortSidePx,
            )
            return rankedPairs.map { (w, h) ->
                list.firstOrNull { it.width == w && it.height == h } ?: Size(w, h)
            }
        }
        return rankList(fastSizes) + rankList(slowSizes)
    }

    private fun partitionByFrameRate(
        sizes: List<Size>,
        minFrameDurationProvider: ((Size) -> Long)?,
        requiredFps: Int,
    ): Pair<List<Size>, List<Size>> {
        if (minFrameDurationProvider == null || requiredFps <= 0) {
            return sizes to emptyList()
        }
        val fast = ArrayList<Size>(sizes.size)
        val slow = ArrayList<Size>()
        for (s in sizes) {
            if (supportsFrameRate(minFrameDurationProvider(s), requiredFps)) {
                fast.add(s)
            } else {
                slow.add(s)
            }
        }
        return fast to slow
    }

    fun previewMinFrameDurationProvider(
        map: android.hardware.camera2.params.StreamConfigurationMap?,
    ): ((Size) -> Long)? {
        if (map == null) return null
        return { size ->
            try {
                map.getOutputMinFrameDuration(SurfaceTexture::class.java, size)
            } catch (_: Throwable) {
                0L
            }
        }
    }

    fun yuvMinFrameDurationProvider(
        map: android.hardware.camera2.params.StreamConfigurationMap?,
    ): ((Size) -> Long)? {
        if (map == null) return null
        return { size ->
            try {
                map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size)
            } catch (_: Throwable) {
                0L
            }
        }
    }

    fun rankPreviewResolutionsForAspect(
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

    fun buildFixedGammaCurvePoints(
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
}
