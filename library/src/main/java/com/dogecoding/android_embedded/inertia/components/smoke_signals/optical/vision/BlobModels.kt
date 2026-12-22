package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision

import kotlin.math.max
import kotlin.math.min

/**
 * Normalized viewport coordinates in [0f, 1f], matching what the user sees on `PreviewView` /
 * `BlobOverlayView`.
 */
data class NormalizedPoint(
    val x: Float,
    val y: Float,
)

/**
 * Controls physical-to-logical lane ordering for multi-lane Direct-NRZ 4B/5B strips:
 * - [AUTO]: decodes both forward (`0→N-1`) and reversed (`N-1→0`) lane orderings as candidates,
 *   rejects invalid groups/length/header early, accepts a length- and checksum-valid packet, and
 *   reports differing valid candidates as ambiguous.
 * - [FORWARD]: physical slots `0..N-1` map directly to logical lanes `L0..L(N-1)` (`L0` = word LSB).
 * - [REVERSED]: physical slots `N-1..0` map to logical lanes `L0..L(N-1)`.
 */
enum class BitOrderMode(val displayName: String) {
    AUTO("Auto (Both)"),
    FORWARD("0→N (Fwd)"),
    REVERSED("N→0 (Rev)"),
}

enum class DetectedBitDirection(val label: String) {
    FORWARD("0→N FWD"),
    REVERSED("N→0 REV"),
}

/**
 * Controls how the optical strip tracker selects the target lane/strip count:
 * - [AUTO]: automatically detects strip/lane count (`1, 2, 4, 8, 16, 32, 64`) from temporal
 *   flashes and Discovery v1 descriptors (default).
 * - [LANES_1]..[LANES_64]: pins the tracker to a fixed lane count (`1x`, `2x`, `4x`, `8x`,
 *   `16x`, `32x`, `64x`). In [LANES_1] mode, single-lane tracking uses relaxed position
 *   tolerance, longer LED-OFF hold, gyro motion prediction, and wider modulating-source
 *   re-anchoring.
 */
enum class LaneCountMode(
    val laneCount: Int?,
    val shortLabel: String,
    val displayName: String,
) {
    AUTO(null, "Auto", "Auto"),
    LANES_1(1, "1x", "1x (Mono)"),
    LANES_2(2, "2x", "2x"),
    LANES_4(4, "4x", "4x"),
    LANES_8(8, "8x", "8x"),
    LANES_16(16, "16x", "16x"),
    LANES_32(32, "32x", "32x"),
    LANES_64(64, "64x", "64x"),
    ;

    companion object {
        fun fromLaneCount(laneCount: Int?): LaneCountMode =
            entries.firstOrNull { it.laneCount == laneCount } ?: AUTO
    }
}

/**
 * Current state of the 1D optical strip auto-tracker.
 */
enum class TrackingStatus(val label: String) {
    MANUAL("MANUAL"),
    SEARCHING("SEEK"),
    LOCKED("LOCKED"),
}

/**
 * Four viewport-normalized corners of the rotated tight cutout ROI around a locked 1D LED strip
 * (`topLeft`, `topRight`, `bottomRight`, `bottomLeft` in strip-local coordinates).
 */
data class StripCutoutQuad(
    val p0: NormalizedPoint,
    val p1: NormalizedPoint,
    val p2: NormalizedPoint,
    val p3: NormalizedPoint,
    val axisDirX: Float,
    val axisDirY: Float,
    val pitchViewport: Float,
    val angleDegrees: Float,
    val perspectiveC: Float,
)

/**
 * Diagnostic snapshot of the auto-adaptive brightness / thresholding state.
 */
data class AdaptiveBrightnessTelemetry(
    val enabled: Boolean = true,
    val calibrated: Boolean = false,
    val globalOff: Float = 0f,
    val globalOn: Float = 0f,
    val effectiveThreshold: Float = 0.35f,
    val perSlotThresholds: List<Float> = emptyList(),
)

/**
 * Default 4-lane role enum (`L0..L3`) for 4-blob strips and tests. Arbitrary lane counts
 * (`1, 2, 4, 8, 16, 32, 64`) use [BlobRegion.laneIndex] and [ChannelSample.laneIndex].
 */
enum class BlobRole(
    val label: String,
    val laneIndex: Int,
) {
    LANE_0("L0", 0),
    LANE_1("L1", 1),
    LANE_2("L2", 2),
    LANE_3("L3", 3),
    ;

    companion object {
        val LANES: List<BlobRole> = entries

        fun forIndex(index: Int): BlobRole =
            entries.getOrElse(index) { LANE_0 }
    }
}

/**
 * Circular sampling region of interest (ROI) for a single light blob in normalized viewport coords.
 * [radius] is relative to `min(viewportWidth, viewportHeight)` (or `min(frameWidth, frameHeight)`
 * when viewport dimensions are unset).
 */
data class BlobRegion(
    val role: BlobRole = BlobRole.LANE_0,
    val center: NormalizedPoint,
    val radius: Float = 0.038f,
    val laneIndex: Int = role.laneIndex,
    val label: String = "L$laneIndex",
)

/**
 * Guide layout presets for 1D multi-lane optical output strips (used before auto-tracking locks
 * onto the physical strip, or when manual fixed-reticle mode is selected).
 */
enum class BlobLayoutPreset(val displayName: String) {
    HORIZONTAL_STRIP("Horizontal Strip"),
    VERTICAL_STRIP("Vertical Strip"),
    ;

    fun defaultRegions(span: Float = DEFAULT_SPAN): List<BlobRegion> =
        regionsForLanes(laneCount = BlobRole.entries.size, span = span)

    fun regionsForLanes(laneCount: Int, span: Float = DEFAULT_SPAN): List<BlobRegion> {
        require(laneCount >= 1) { "laneCount must be >= 1" }
        val clampedSpan = span.coerceIn(0.30f, 0.92f)
        if (laneCount == 1) {
            return listOf(
                BlobRegion(
                    role = BlobRole.LANE_0,
                    center = NormalizedPoint(x = 0.50f, y = 0.50f),
                    radius = 0.060f,
                    laneIndex = 0,
                    label = "L0",
                ),
            )
        }
        val halfSpan = clampedSpan / 2f
        val step = clampedSpan / (laneCount - 1)
        val blobRadius = (step * 0.24f).coerceIn(0.005f, 0.048f)

        return when (this) {
            HORIZONTAL_STRIP -> {
                val startX = 0.50f - halfSpan
                List(laneCount) { index ->
                    BlobRegion(
                        role = BlobRole.forIndex(index),
                        center = NormalizedPoint(x = startX + index * step, y = 0.50f),
                        radius = blobRadius,
                        laneIndex = index,
                        label = "L$index",
                    )
                }
            }

            VERTICAL_STRIP -> {
                val startY = 0.50f - halfSpan
                List(laneCount) { index ->
                    BlobRegion(
                        role = BlobRole.forIndex(index),
                        center = NormalizedPoint(x = 0.50f, y = startY + index * step),
                        radius = blobRadius,
                        laneIndex = index,
                        label = "L$index",
                    )
                }
            }
        }
    }

    companion object {
        const val DEFAULT_SPAN = 0.64f
    }
}

/**
 * Sampled luminance, optional RGB channels, and binarized state for one optical region on a single
 * camera frame.
 * - [luminance]: net background-subtracted contrast (or raw luminance) normalized to `[0f, 1f]`.
 * - [rawLuminance]: raw peak luminance normalized to `[0f, 1f]`.
 * - [backgroundLuminance]: local perpendicular dark reference normalized to `[0f, 1f]`.
 * - [red], [green], [blue]: background-subtracted net RGB components in `[0f, 1f]` (equal to
 *   [luminance] when the frame has no chroma planes).
 * - [rawRed], [rawGreen], [rawBlue]: raw core mean RGB components in `[0f, 1f]`.
 */
data class ChannelSample(
    val role: BlobRole = BlobRole.LANE_0,
    val luminance: Float,
    val isHigh: Boolean,
    val rawLuminance: Float = luminance,
    val backgroundLuminance: Float = 0f,
    val laneIndex: Int = role.laneIndex,
    val red: Float = luminance,
    val green: Float = luminance,
    val blue: Float = luminance,
    val rawRed: Float = rawLuminance,
    val rawGreen: Float = rawLuminance,
    val rawBlue: Float = rawLuminance,
)

/**
 * Complete N-lane optical snapshot extracted from a single camera frame.
 * Channels are stored in physical slot order `0 until N`.
 * [laneMask] carries the low-31-bit binary state mask (`bit i = channels[i].isHigh`).
 */
data class FrameBlobSnapshot(
    val timestampNs: Long,
    val channels: List<ChannelSample>,
    val laneMask: Int = 0,
    val clockHigh: Boolean = false,
    val rawNibble: Int = laneMask,
) {
    fun channelFor(role: BlobRole): ChannelSample =
        channels.first { it.role == role }

    /**
     * Reinterprets the same `N` physical slot samples in reversed spatial order:
     * `slot (N-1) -> lane 0`, ..., `slot 0 -> lane (N-1)`.
     */
    fun reversedOrder(): FrameBlobSnapshot {
        val count = channels.size
        if (count <= 1) return this
        val lastSlot = count - 1
        var reversedMask = 0
        val remapped = ArrayList<ChannelSample>(count)
        for (laneIdx in 0 until count) {
            val slot = channels[lastSlot - laneIdx]
            if (slot.isHigh && laneIdx < 31) {
                reversedMask = reversedMask or (1 shl laneIdx)
            }
            remapped.add(
                ChannelSample(
                    role = BlobRole.forIndex(laneIdx),
                    luminance = slot.luminance,
                    isHigh = slot.isHigh,
                    rawLuminance = slot.rawLuminance,
                    backgroundLuminance = slot.backgroundLuminance,
                    laneIndex = laneIdx,
                    red = slot.red,
                    green = slot.green,
                    blue = slot.blue,
                    rawRed = slot.rawRed,
                    rawGreen = slot.rawGreen,
                    rawBlue = slot.rawBlue,
                ),
            )
        }
        return FrameBlobSnapshot(
            timestampNs = timestampNs,
            channels = remapped,
            laneMask = reversedMask,
            clockHigh = false,
            rawNibble = reversedMask,
        )
    }
}

/**
 * Lightweight, allocation-friendly view of a camera frame's Y (luminance) plane.
 *
 * When [viewportWidth] and [viewportHeight] are provided (from `PreviewView`),
 * [viewportToUprightNormalized] and [uprightNormalizedToViewport] apply the exact `PreviewView`
 * `fillCenter` aspect-ratio crop transform in both directions.
 *
 * Optional [gyroShiftNormX], [gyroShiftNormY], and [gyroDeltaRollRad] carry gyroscope-predicted
 * inter-frame camera motion in upright-normalized coordinates to keep the 1D strip tracker locked
 * across handheld tremor and all-dark frames.
 */
class LuminanceFrame(
    val width: Int,
    val height: Int,
    val rowStride: Int,
    val pixelStride: Int,
    val rotationDegrees: Int,
    val timestampNs: Long,
    val yPlane: ByteArray,
    val viewportWidth: Int = 0,
    val viewportHeight: Int = 0,
    val gyroShiftNormX: Float = 0f,
    val gyroShiftNormY: Float = 0f,
    val gyroDeltaRollRad: Float = 0f,
    val uPlane: ByteArray? = null,
    val vPlane: ByteArray? = null,
    val uvRowStride: Int = 0,
    val uvPixelStride: Int = 0,
) {
    val hasColorPlanes: Boolean =
        uPlane != null && vPlane != null && uvRowStride > 0 && uvPixelStride > 0

    val normalizedRotation: Int = ((rotationDegrees % 360) + 360) % 360
    val uprightWidth: Int = if (normalizedRotation == 90 || normalizedRotation == 270) height else width
    val uprightHeight: Int = if (normalizedRotation == 90 || normalizedRotation == 270) width else height

    // Precomputed fillCenter mapping between viewport normalized (vx, vy) and upright image normalized (fx, fy).
    private val hasViewportMapping: Boolean =
        viewportWidth > 0 && viewportHeight > 0 && uprightWidth > 0 && uprightHeight > 0
    private val fillScale: Float = if (hasViewportMapping) {
        max(viewportWidth.toFloat() / uprightWidth.toFloat(), viewportHeight.toFloat() / uprightHeight.toFloat())
    } else {
        1f
    }
    private val scaledImageWidth: Float = uprightWidth * fillScale
    private val scaledImageHeight: Float = uprightHeight * fillScale
    private val cropOffsetX: Float = if (hasViewportMapping) (scaledImageWidth - viewportWidth) * 0.5f else 0f
    private val cropOffsetY: Float = if (hasViewportMapping) (scaledImageHeight - viewportHeight) * 0.5f else 0f

    /**
     * Converts a circle radius specified as a fraction of `min(viewportWidth, viewportHeight)`
     * into upright image normalized radii `(rx, ry)`.
     */
    fun viewportRadiusToUprightRadii(normalizedRadius: Float): Pair<Float, Float> {
        if (!hasViewportMapping) return normalizedRadius to normalizedRadius
        val radiusPx = normalizedRadius * min(viewportWidth, viewportHeight).toFloat()
        return (radiusPx / scaledImageWidth) to (radiusPx / scaledImageHeight)
    }

    /**
     * Converts an upright image pixel radius into a viewport-normalized radius relative to
     * `min(viewportWidth, viewportHeight)`.
     */
    fun uprightPixelRadiusToViewportRadius(uprightRadiusPx: Float): Float {
        if (!hasViewportMapping) {
            val minUpright = min(uprightWidth, uprightHeight).coerceAtLeast(1).toFloat()
            return uprightRadiusPx / minUpright
        }
        val minViewport = min(viewportWidth, viewportHeight).coerceAtLeast(1).toFloat()
        return (uprightRadiusPx * fillScale) / minViewport
    }

    /**
     * Maps a normalized `PreviewView` / `BlobOverlayView` coordinate ([vx], [vy] in 0..1)
     * through the exact `fillCenter` crop into upright image normalized coordinates.
     */
    fun viewportToUprightNormalized(vx: Float, vy: Float): Pair<Float, Float> {
        if (!hasViewportMapping) return vx to vy
        val fx = (vx * viewportWidth + cropOffsetX) / scaledImageWidth
        val fy = (vy * viewportHeight + cropOffsetY) / scaledImageHeight
        return fx to fy
    }

    /**
     * Exact inverse of [viewportToUprightNormalized]: maps an upright image normalized
     * coordinate ([fx], [fy] in 0..1) into `PreviewView` / `BlobOverlayView` normalized coords.
     */
    fun uprightNormalizedToViewport(fx: Float, fy: Float): NormalizedPoint {
        if (!hasViewportMapping) return NormalizedPoint(fx, fy)
        val vx = (fx * scaledImageWidth - cropOffsetX) / viewportWidth.toFloat()
        val vy = (fy * scaledImageHeight - cropOffsetY) / viewportHeight.toFloat()
        return NormalizedPoint(vx, vy)
    }

    /**
     * Reads a viewport-normalized coordinate ([vx], [vy] in 0..1) matching `PreviewView`'s
     * `fillCenter` display and returns Y in 0..255.
     */
    fun sampleNormalizedViewport(vx: Float, vy: Float): Int {
        val (fx, fy) = viewportToUprightNormalized(vx, vy)
        return sampleNormalizedUpright(fx, fy)
    }

    /**
     * Reads an upright image pixel coordinate ([ux], [uy]) directly and returns Y in 0..255.
     */
    fun sampleUprightPixel(ux: Int, uy: Int): Int {
        val cx = ux.coerceIn(0, uprightWidth - 1)
        val cy = uy.coerceIn(0, uprightHeight - 1)
        val bx: Int
        val by: Int
        when (normalizedRotation) {
            90 -> {
                bx = cy
                by = (height - 1) - cx
            }
            180 -> {
                bx = (width - 1) - cx
                by = (height - 1) - cy
            }
            270 -> {
                bx = (width - 1) - cy
                by = cx
            }
            else -> {
                bx = cx
                by = cy
            }
        }
        val index = by * rowStride + bx * pixelStride
        return if (index in yPlane.indices) {
            yPlane[index].toInt() and 0xFF
        } else {
            0
        }
    }

    /**
     * Reads an upright image-normalized coordinate ([nx], [ny] in 0..1) and returns Y in 0..255.
     */
    fun sampleNormalizedUpright(nx: Float, ny: Float): Int {
        val clampedX = nx.coerceIn(0f, 1f)
        val clampedY = ny.coerceIn(0f, 1f)
        val ux = (clampedX * (uprightWidth - 1)).toInt()
        val uy = (clampedY * (uprightHeight - 1)).toInt()
        return sampleUprightPixel(ux, uy)
    }

    /**
     * Reads an upright image pixel coordinate ([ux], [uy]) and returns packed RGB `0xRRGGBB`
     * (BT.601 full-range YUV_420_888 conversion when [hasColorPlanes] is true, or grayscale
     * `(y, y, y)` otherwise). Zero-allocation for tight per-frame loops.
     */
    fun sampleUprightRgb(ux: Int, uy: Int): Int {
        val cx = ux.coerceIn(0, uprightWidth - 1)
        val cy = uy.coerceIn(0, uprightHeight - 1)
        val bx: Int
        val by: Int
        when (normalizedRotation) {
            90 -> {
                bx = cy
                by = (height - 1) - cx
            }
            180 -> {
                bx = (width - 1) - cx
                by = (height - 1) - cy
            }
            270 -> {
                bx = (width - 1) - cy
                by = cx
            }
            else -> {
                bx = cx
                by = cy
            }
        }
        val yIdx = by * rowStride + bx * pixelStride
        val y = if (yIdx in yPlane.indices) yPlane[yIdx].toInt() and 0xFF else 0
        val uArr = uPlane
        val vArr = vPlane
        if (uArr == null || vArr == null || uvRowStride <= 0 || uvPixelStride <= 0) {
            return (y shl 16) or (y shl 8) or y
        }
        val uvIdx = (by ushr 1) * uvRowStride + (bx ushr 1) * uvPixelStride
        if (uvIdx !in uArr.indices || uvIdx !in vArr.indices) {
            return (y shl 16) or (y shl 8) or y
        }
        val u = (uArr[uvIdx].toInt() and 0xFF) - 128
        val v = (vArr[uvIdx].toInt() and 0xFF) - 128
        val r = (y + ((359 * v) shr 8)).coerceIn(0, 255)
        val g = (y - ((88 * u + 183 * v) shr 8)).coerceIn(0, 255)
        val b = (y + ((454 * u) shr 8)).coerceIn(0, 255)
        return (r shl 16) or (g shl 8) or b
    }

    /**
     * Reads an upright image-normalized coordinate ([nx], [ny] in 0..1) and returns packed `0xRRGGBB`.
     */
    fun sampleNormalizedUprightRgb(nx: Float, ny: Float): Int {
        val clampedX = nx.coerceIn(0f, 1f)
        val clampedY = ny.coerceIn(0f, 1f)
        val ux = (clampedX * (uprightWidth - 1)).toInt()
        val uy = (clampedY * (uprightHeight - 1)).toInt()
        return sampleUprightRgb(ux, uy)
    }

    /**
     * Reads an upright image pixel coordinate ([ux], [uy]) and returns `max(R, G, B)` in 0..255
     * when chroma planes are available (keeping pure blue/red RGB discovery cells at full
     * amplitude instead of BT.601's 0.114× Y attenuation), or Y when [hasColorPlanes] is false.
     */
    fun sampleUprightPeakChannel(ux: Int, uy: Int): Int {
        if (!hasColorPlanes) return sampleUprightPixel(ux, uy)
        val rgb = sampleUprightRgb(ux, uy)
        val r = (rgb ushr 16) and 0xFF
        val g = (rgb ushr 8) and 0xFF
        val b = rgb and 0xFF
        return max(r, max(g, b))
    }

    /**
     * Reads an upright image-normalized coordinate ([nx], [ny] in 0..1) and returns `max(R, G, B)`
     * in 0..255 when [hasColorPlanes] is true, or Y otherwise.
     */
    fun sampleNormalizedUprightPeakChannel(nx: Float, ny: Float): Int {
        if (!hasColorPlanes) return sampleNormalizedUpright(nx, ny)
        val clampedX = nx.coerceIn(0f, 1f)
        val clampedY = ny.coerceIn(0f, 1f)
        val ux = (clampedX * (uprightWidth - 1)).toInt()
        val uy = (clampedY * (uprightHeight - 1)).toInt()
        return sampleUprightPeakChannel(ux, uy)
    }
}
