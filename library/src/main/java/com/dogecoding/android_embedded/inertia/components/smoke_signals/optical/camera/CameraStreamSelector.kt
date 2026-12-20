package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.camera

import android.graphics.ImageFormat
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
 * Stateless Camera2 / CameraX stream selection helpers: FPS range selection, analysis & preview
 * resolution ranking, fixed gamma tonemap curve generation, integer zoom snapping, and gyro FOV
 * calibration from lens/sensor characteristics.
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

    @OptIn(ExperimentalCamera2Interop::class)
    fun selectPreferredAnalysisAspectRatio(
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

    fun rankAnalysisSizes(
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
