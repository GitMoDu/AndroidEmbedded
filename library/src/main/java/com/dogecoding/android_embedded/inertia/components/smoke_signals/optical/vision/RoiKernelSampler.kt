package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision

import kotlin.math.hypot
import kotlin.math.max

/**
 * Performs zero-allocation pixel-level circular/elliptical grid sampling and perpendicular
 * background sampling for each [BlobRegion] slot in a [LuminanceFrame], tracking per-slot
 * calibrated ON-state core-area fill fractions so both point LEDs and wide flat-top tiles scale
 * accurately under rolling shutter.
 */
internal class RoiKernelSampler {
    private var slotCount = DEFAULT_SLOT_COUNT

    var rawReds = FloatArray(DEFAULT_SLOT_COUNT)
        private set
    var rawGreens = FloatArray(DEFAULT_SLOT_COUNT)
        private set
    var rawBlues = FloatArray(DEFAULT_SLOT_COUNT)
        private set
    var netReds = FloatArray(DEFAULT_SLOT_COUNT)
        private set
    var netGreens = FloatArray(DEFAULT_SLOT_COUNT)
        private set
    var netBlues = FloatArray(DEFAULT_SLOT_COUNT)
        private set

    var rawPerpBgs = FloatArray(DEFAULT_SLOT_COUNT)
        private set
    var rawPerpBgR = FloatArray(DEFAULT_SLOT_COUNT)
        private set
    var rawPerpBgG = FloatArray(DEFAULT_SLOT_COUNT)
        private set
    var rawPerpBgB = FloatArray(DEFAULT_SLOT_COUNT)
        private set

    // Calibrated ON-state core-area fill fraction per slot [ADAPTIVE_MIN_CORE_AREA_FRAC .. 1.0].
    // Tiny point LEDs settle near ~0.12-0.30 (avoiding background dilution), while wide flat-top
    // square tiles settle near ~1.0 so rolling-shutter partial frames scale linearly (~0.5 at 50%)
    // instead of cherry-picking a tiny lit slice and reporting 100% full brightness.
    private var slotRefCoreFrac = FloatArray(DEFAULT_SLOT_COUNT) { ADAPTIVE_MIN_CORE_AREA_FRAC }
    private val gridSamples = IntArray((2 * GRID_STEPS + 1) * (2 * GRID_STEPS + 1))
    private val gridRgbSamples = IntArray((2 * GRID_STEPS + 1) * (2 * GRID_STEPS + 1))

    fun ensureSlotCount(count: Int) {
        val target = count.coerceAtLeast(1)
        if (slotCount == target) return
        slotCount = target
        rawReds = FloatArray(target)
        rawGreens = FloatArray(target)
        rawBlues = FloatArray(target)
        netReds = FloatArray(target)
        netGreens = FloatArray(target)
        netBlues = FloatArray(target)
        rawPerpBgs = FloatArray(target)
        rawPerpBgR = FloatArray(target)
        rawPerpBgG = FloatArray(target)
        rawPerpBgB = FloatArray(target)
        slotRefCoreFrac = FloatArray(target) { ADAPTIVE_MIN_CORE_AREA_FRAC }
    }

    fun reset() {
        rawPerpBgs.fill(0f)
        rawPerpBgR.fill(0f)
        rawPerpBgG.fill(0f)
        rawPerpBgB.fill(0f)
        slotRefCoreFrac.fill(ADAPTIVE_MIN_CORE_AREA_FRAC)
    }

    fun clearPerpBackground(slotIdx: Int) {
        rawPerpBgs[slotIdx] = 0f
        rawPerpBgR[slotIdx] = 0f
        rawPerpBgG[slotIdx] = 0f
        rawPerpBgB[slotIdx] = 0f
    }

    fun recordMonochromePerpBackground(slotIdx: Int, bg: Float) {
        rawPerpBgs[slotIdx] = bg
        rawPerpBgR[slotIdx] = bg
        rawPerpBgG[slotIdx] = bg
        rawPerpBgB[slotIdx] = bg
    }

    fun setMonochromeColorChannels(slotIdx: Int, rawPeak: Float, net: Float) {
        rawReds[slotIdx] = rawPeak
        rawGreens[slotIdx] = rawPeak
        rawBlues[slotIdx] = rawPeak
        netReds[slotIdx] = net
        netGreens[slotIdx] = net
        netBlues[slotIdx] = net
    }

    fun resolvePerpendicularAxis(
        frame: LuminanceFrame,
        regions: List<BlobRegion>,
        stripAxisUpright: Pair<Float, Float>?,
    ): Pair<Float, Float> {
        stripAxisUpright?.let { (dx, dy) ->
            return -dy to dx
        }
        if (regions.size >= 2) {
            val (fx0, fy0) = frame.viewportToUprightNormalized(regions.first().center.x, regions.first().center.y)
            val (fx1, fy1) = frame.viewportToUprightNormalized(regions.last().center.x, regions.last().center.y)
            val vx = (fx1 - fx0) * frame.uprightWidth
            val vy = (fy1 - fy0) * frame.uprightHeight
            val len = hypot(vx.toDouble(), vy.toDouble()).toFloat()
            if (len > 1f) {
                val dx = vx / len
                val dy = vy / len
                return -dy to dx
            }
        }
        return 0f to 1f
    }

    fun samplePerpendicularBackground(
        frame: LuminanceFrame,
        region: BlobRegion,
        perpX: Float,
        perpY: Float,
    ): Float {
        val (cxNorm, cyNorm) = frame.viewportToUprightNormalized(region.center.x, region.center.y)
        val (rxNorm, ryNorm) = frame.viewportRadiusToUprightRadii(region.radius)
        val cx = cxNorm * (frame.uprightWidth - 1)
        val cy = cyNorm * (frame.uprightHeight - 1)
        val radiusPx = max(rxNorm * frame.uprightWidth, ryNorm * frame.uprightHeight).coerceAtLeast(3f)

        val d1 = radiusPx * 1.65f
        val d2 = radiusPx * 2.45f
        val d3 = radiusPx * 3.35f

        var min1 = 255
        var min2 = 255
        var min3 = 255

        fun observeBg(v: Int) {
            if (v <= min1) {
                min3 = min2
                min2 = min1
                min1 = v
            } else if (v <= min2) {
                min3 = min2
                min2 = v
            } else if (v < min3) {
                min3 = v
            }
        }

        observeBg(frame.sampleUprightPixel((cx + perpX * d1).toInt(), (cy + perpY * d1).toInt()))
        observeBg(frame.sampleUprightPixel((cx - perpX * d1).toInt(), (cy - perpY * d1).toInt()))
        observeBg(frame.sampleUprightPixel((cx + perpX * d2).toInt(), (cy + perpY * d2).toInt()))
        observeBg(frame.sampleUprightPixel((cx - perpX * d2).toInt(), (cy - perpY * d2).toInt()))
        observeBg(frame.sampleUprightPixel((cx + perpX * d3).toInt(), (cy + perpY * d3).toInt()))
        observeBg(frame.sampleUprightPixel((cx - perpX * d3).toInt(), (cy - perpY * d3).toInt()))

        return ((min1 + min2 + min3) / 3f) / 255f
    }

    fun samplePerpendicularBackgroundRgb(
        frame: LuminanceFrame,
        region: BlobRegion,
        perpX: Float,
        perpY: Float,
        slotIdx: Int,
    ): Float {
        val (cxNorm, cyNorm) = frame.viewportToUprightNormalized(region.center.x, region.center.y)
        val (rxNorm, ryNorm) = frame.viewportRadiusToUprightRadii(region.radius)
        val cx = cxNorm * (frame.uprightWidth - 1)
        val cy = cyNorm * (frame.uprightHeight - 1)
        val radiusPx = max(rxNorm * frame.uprightWidth, ryNorm * frame.uprightHeight).coerceAtLeast(3f)

        val d1 = radiusPx * 1.65f
        val d2 = radiusPx * 2.45f
        val d3 = radiusPx * 3.35f

        var minPeak1 = 256
        var minPeak2 = 256
        var minPeak3 = 256
        var rgb1 = 0
        var rgb2 = 0
        var rgb3 = 0

        fun observeRgb(rgb: Int) {
            val r = (rgb ushr 16) and 0xFF
            val g = (rgb ushr 8) and 0xFF
            val b = rgb and 0xFF
            val peak = max(r, max(g, b))
            if (peak <= minPeak1) {
                minPeak3 = minPeak2; rgb3 = rgb2
                minPeak2 = minPeak1; rgb2 = rgb1
                minPeak1 = peak; rgb1 = rgb
            } else if (peak <= minPeak2) {
                minPeak3 = minPeak2; rgb3 = rgb2
                minPeak2 = peak; rgb2 = rgb
            } else if (peak < minPeak3) {
                minPeak3 = peak; rgb3 = rgb
            }
        }

        observeRgb(frame.sampleUprightRgb((cx + perpX * d1).toInt(), (cy + perpY * d1).toInt()))
        observeRgb(frame.sampleUprightRgb((cx - perpX * d1).toInt(), (cy - perpY * d1).toInt()))
        observeRgb(frame.sampleUprightRgb((cx + perpX * d2).toInt(), (cy + perpY * d2).toInt()))
        observeRgb(frame.sampleUprightRgb((cx - perpX * d2).toInt(), (cy - perpY * d2).toInt()))
        observeRgb(frame.sampleUprightRgb((cx + perpX * d3).toInt(), (cy + perpY * d3).toInt()))
        observeRgb(frame.sampleUprightRgb((cx - perpX * d3).toInt(), (cy - perpY * d3).toInt()))

        val inv = 1f / (3f * 255f)
        val bgR = (((rgb1 ushr 16) and 0xFF) + ((rgb2 ushr 16) and 0xFF) + ((rgb3 ushr 16) and 0xFF)) * inv
        val bgG = (((rgb1 ushr 8) and 0xFF) + ((rgb2 ushr 8) and 0xFF) + ((rgb3 ushr 8) and 0xFF)) * inv
        val bgB = ((rgb1 and 0xFF) + (rgb2 and 0xFF) + (rgb3 and 0xFF)) * inv
        val bgPeak = ((minPeak1 + minPeak2 + minPeak3) * inv).coerceIn(0f, 1f)
        rawPerpBgs[slotIdx] = bgPeak
        rawPerpBgR[slotIdx] = bgR
        rawPerpBgG[slotIdx] = bgG
        rawPerpBgB[slotIdx] = bgB
        return bgPeak
    }

    fun sampleRegionCoreMean(
        frame: LuminanceFrame,
        region: BlobRegion,
    ): Float {
        val (cx, cy) = frame.viewportToUprightNormalized(region.center.x, region.center.y)
        val (rx, ry) = frame.viewportRadiusToUprightRadii(region.radius)

        var count = 0
        var minVal = 255
        var peak = 0

        val invSteps = 1f / GRID_STEPS
        for (iy in -GRID_STEPS..GRID_STEPS) {
            val nyOffset = iy * invSteps
            val nyOffsetSq = nyOffset * nyOffset
            val sampleY = cy + nyOffset * ry
            for (ix in -GRID_STEPS..GRID_STEPS) {
                val nxOffset = ix * invSteps
                if (nxOffset * nxOffset + nyOffsetSq > 1.0f) continue
                val v = frame.sampleNormalizedUpright(cx + nxOffset * rx, sampleY)
                gridSamples[count++] = v
                if (v < minVal) minVal = v
                if (v > peak) peak = v
            }
        }
        if (count == 0 || peak == 0) return 0f
        if (peak <= minVal) return peak / 255f

        val coreFloor = minVal + ((peak - minVal) * CORE_MEAN_FLOOR_FRAC).toInt()
        var sum = 0
        var coreCount = 0
        for (i in 0 until count) {
            val v = gridSamples[i]
            if (v >= coreFloor) {
                sum += v
                coreCount++
            }
        }
        return if (coreCount > 0) (sum.toFloat() / coreCount) / 255f else peak / 255f
    }

    fun sampleRegionAdaptiveCoreNet(
        frame: LuminanceFrame,
        region: BlobRegion,
        slotIdx: Int,
        bgByte: Int = 0,
        perpX: Float = 0f,
        perpY: Float = 1f,
        alongScale: Float = 1.0f,
    ): Float {
        val (cx, cy) = frame.viewportToUprightNormalized(region.center.x, region.center.y)
        val (rx, ry) = frame.viewportRadiusToUprightRadii(region.radius)

        var count = 0
        var minVal = 255
        var peak = 0

        val invSteps = 1f / GRID_STEPS
        if (alongScale >= 0.99f) {
            for (iy in -GRID_STEPS..GRID_STEPS) {
                val nyOffset = iy * invSteps
                val nyOffsetSq = nyOffset * nyOffset
                val sampleY = cy + nyOffset * ry
                for (ix in -GRID_STEPS..GRID_STEPS) {
                    val nxOffset = ix * invSteps
                    if (nxOffset * nxOffset + nyOffsetSq > 1.0f) continue
                    val v = frame.sampleNormalizedUpright(cx + nxOffset * rx, sampleY)
                    gridSamples[count++] = v
                    if (v < minVal) minVal = v
                    if (v > peak) peak = v
                }
            }
        } else {
            val maxW = (frame.uprightWidth - 1).coerceAtLeast(1)
            val maxH = (frame.uprightHeight - 1).coerceAtLeast(1)
            val cxPx = cx * maxW
            val cyPx = cy * maxH
            val radiusPx = max(rx * maxW, ry * maxH).coerceAtLeast(2f)
            val axisX = perpY
            val axisY = -perpX
            for (iy in -GRID_STEPS..GRID_STEPS) {
                val nyOffset = iy * invSteps
                val nyOffsetSq = nyOffset * nyOffset
                val perpPx = nyOffset * radiusPx
                for (ix in -GRID_STEPS..GRID_STEPS) {
                    val nxOffset = ix * invSteps
                    if (nxOffset * nxOffset + nyOffsetSq > 1.0f) continue
                    val alongPx = nxOffset * alongScale * radiusPx
                    val sx = (cxPx + axisX * alongPx + perpX * perpPx).toInt()
                    val sy = (cyPx + axisY * alongPx + perpY * perpPx).toInt()
                    val v = frame.sampleUprightPixel(sx, sy)
                    gridSamples[count++] = v
                    if (v < minVal) minVal = v
                    if (v > peak) peak = v
                }
            }
        }
        if (count == 0 || peak == 0) return 0f
        val bgFloor = bgByte.coerceIn(0, 255)
        if (peak <= bgFloor) return 0f

        val coreBase = if (peak - minVal < ((peak - bgFloor) * 0.25f).toInt()) {
            bgFloor
        } else {
            max(minVal, bgFloor)
        }
        val coreFloor = if (peak > coreBase) {
            coreBase + ((peak - coreBase) * CORE_MEAN_FLOOR_FRAC).toInt()
        } else {
            peak
        }
        val haloFloor = if (peak > coreBase) {
            coreBase + ((peak - coreBase) * ADAPTIVE_HALO_FLOOR_FRAC).toInt()
        } else {
            peak
        }
        var netSum = 0
        var coreCount = 0
        for (i in 0 until count) {
            val v = gridSamples[i]
            if (v >= haloFloor) {
                netSum += (v - bgFloor)
                if (v >= coreFloor) {
                    coreCount++
                }
            }
        }
        if (coreCount == 0) return 0f
        val effectiveMinCoreFrac = updateAndResolveMinCoreFrac(slotIdx, coreCount, count, peak - bgFloor)
        val minCoreCount = max(1, (count * effectiveMinCoreFrac).toInt())
        val denom = max(coreCount, minCoreCount)
        return (netSum.toFloat() / (denom * 255f)).coerceIn(0f, 1f)
    }

    fun sampleRegionCoreMeanRgb(
        frame: LuminanceFrame,
        region: BlobRegion,
        slotIdx: Int,
    ): Float {
        val (cx, cy) = frame.viewportToUprightNormalized(region.center.x, region.center.y)
        val (rx, ry) = frame.viewportRadiusToUprightRadii(region.radius)

        var count = 0
        var minVal = 255
        var peak = 0

        val invSteps = 1f / GRID_STEPS
        for (iy in -GRID_STEPS..GRID_STEPS) {
            val nyOffset = iy * invSteps
            val nyOffsetSq = nyOffset * nyOffset
            val sampleY = cy + nyOffset * ry
            for (ix in -GRID_STEPS..GRID_STEPS) {
                val nxOffset = ix * invSteps
                if (nxOffset * nxOffset + nyOffsetSq > 1.0f) continue
                val rgb = frame.sampleNormalizedUprightRgb(cx + nxOffset * rx, sampleY)
                val r = (rgb ushr 16) and 0xFF
                val g = (rgb ushr 8) and 0xFF
                val b = rgb and 0xFF
                val v = max(r, max(g, b))
                gridRgbSamples[count] = rgb
                gridSamples[count] = v
                count++
                if (v < minVal) minVal = v
                if (v > peak) peak = v
            }
        }
        if (count == 0 || peak == 0) {
            setMonochromeColorChannels(slotIdx, 0f, 0f)
            return 0f
        }
        val coreFloor = if (peak > minVal) {
            minVal + ((peak - minVal) * CORE_MEAN_FLOOR_FRAC).toInt()
        } else {
            minVal
        }
        var sumV = 0
        var sumR = 0
        var sumG = 0
        var sumB = 0
        var coreCount = 0
        for (i in 0 until count) {
            val v = gridSamples[i]
            if (v >= coreFloor) {
                val rgb = gridRgbSamples[i]
                sumV += v
                sumR += (rgb ushr 16) and 0xFF
                sumG += (rgb ushr 8) and 0xFF
                sumB += rgb and 0xFF
                coreCount++
            }
        }
        if (coreCount == 0) {
            val f = peak / 255f
            setMonochromeColorChannels(slotIdx, f, f)
            return f
        }
        val inv = 1f / (coreCount * 255f)
        val rawR = (sumR * inv).coerceIn(0f, 1f)
        val rawG = (sumG * inv).coerceIn(0f, 1f)
        val rawB = (sumB * inv).coerceIn(0f, 1f)
        rawReds[slotIdx] = rawR; rawGreens[slotIdx] = rawG; rawBlues[slotIdx] = rawB
        netReds[slotIdx] = rawR; netGreens[slotIdx] = rawG; netBlues[slotIdx] = rawB
        return (sumV * inv).coerceIn(0f, 1f)
    }

    fun sampleRegionAdaptiveCoreNetRgb(
        frame: LuminanceFrame,
        region: BlobRegion,
        slotIdx: Int,
        bgByte: Int,
        bgR: Float,
        bgG: Float,
        bgB: Float,
        perpX: Float,
        perpY: Float,
        alongScale: Float,
    ): Float {
        val (cx, cy) = frame.viewportToUprightNormalized(region.center.x, region.center.y)
        val (rx, ry) = frame.viewportRadiusToUprightRadii(region.radius)

        var count = 0
        var minVal = 255
        var peak = 0

        val invSteps = 1f / GRID_STEPS
        if (alongScale >= 0.99f) {
            for (iy in -GRID_STEPS..GRID_STEPS) {
                val nyOffset = iy * invSteps
                val nyOffsetSq = nyOffset * nyOffset
                val sampleY = cy + nyOffset * ry
                for (ix in -GRID_STEPS..GRID_STEPS) {
                    val nxOffset = ix * invSteps
                    if (nxOffset * nxOffset + nyOffsetSq > 1.0f) continue
                    val rgb = frame.sampleNormalizedUprightRgb(cx + nxOffset * rx, sampleY)
                    val r = (rgb ushr 16) and 0xFF
                    val g = (rgb ushr 8) and 0xFF
                    val b = rgb and 0xFF
                    val v = max(r, max(g, b))
                    gridRgbSamples[count] = rgb
                    gridSamples[count] = v
                    count++
                    if (v < minVal) minVal = v
                    if (v > peak) peak = v
                }
            }
        } else {
            val maxW = (frame.uprightWidth - 1).coerceAtLeast(1)
            val maxH = (frame.uprightHeight - 1).coerceAtLeast(1)
            val cxPx = cx * maxW
            val cyPx = cy * maxH
            val radiusPx = max(rx * maxW, ry * maxH).coerceAtLeast(2f)
            val axisX = perpY
            val axisY = -perpX
            for (iy in -GRID_STEPS..GRID_STEPS) {
                val nyOffset = iy * invSteps
                val nyOffsetSq = nyOffset * nyOffset
                val perpPx = nyOffset * radiusPx
                for (ix in -GRID_STEPS..GRID_STEPS) {
                    val nxOffset = ix * invSteps
                    if (nxOffset * nxOffset + nyOffsetSq > 1.0f) continue
                    val alongPx = nxOffset * alongScale * radiusPx
                    val sx = (cxPx + axisX * alongPx + perpX * perpPx).toInt()
                    val sy = (cyPx + axisY * alongPx + perpY * perpPx).toInt()
                    val rgb = frame.sampleUprightRgb(sx, sy)
                    val r = (rgb ushr 16) and 0xFF
                    val g = (rgb ushr 8) and 0xFF
                    val b = rgb and 0xFF
                    val v = max(r, max(g, b))
                    gridRgbSamples[count] = rgb
                    gridSamples[count] = v
                    count++
                    if (v < minVal) minVal = v
                    if (v > peak) peak = v
                }
            }
        }

        if (count == 0) {
            setMonochromeColorChannels(slotIdx, 0f, 0f)
            return 0f
        }

        val bgFloor = bgByte.coerceIn(0, 255)
        val isFlatPlateau = peak > bgFloor && (peak - minVal) < ((peak - bgFloor) * 0.25f).toInt()

        var netVal = 0f
        var effectiveMinCoreFrac = max(ADAPTIVE_MIN_CORE_AREA_FRAC, slotRefCoreFrac[slotIdx] * 0.95f)
        if (peak > bgFloor) {
            val coreBase = if (isFlatPlateau) bgFloor else max(minVal, bgFloor)
            val coreFloor = if (peak > coreBase) {
                coreBase + ((peak - coreBase) * CORE_MEAN_FLOOR_FRAC).toInt()
            } else {
                peak
            }
            val haloFloor = if (peak > coreBase) {
                coreBase + ((peak - coreBase) * ADAPTIVE_HALO_FLOOR_FRAC).toInt()
            } else {
                peak
            }
            var netSum = 0
            var coreCount = 0
            for (i in 0 until count) {
                val v = gridSamples[i]
                if (v >= haloFloor) {
                    netSum += (v - bgFloor)
                    if (v >= coreFloor) {
                        coreCount++
                    }
                }
            }
            if (coreCount > 0) {
                effectiveMinCoreFrac = updateAndResolveMinCoreFrac(slotIdx, coreCount, count, peak - bgFloor)
                val minCoreCount = max(1, (count * effectiveMinCoreFrac).toInt())
                val denom = max(coreCount, minCoreCount)
                netVal = (netSum.toFloat() / (denom * 255f)).coerceIn(0f, 1f)
            }
        }

        // Continuous core RGB mean over the brightest pixels of the ROI (no cliff at bgFloor),
        // scaled by the slot's calibrated ON core-area denominator so rolling-shutter splits on
        // flat-top square tiles produce symmetric ~0.5 RGB transitions instead of cherry-picking
        // a tiny lit slice and reporting 100% full color.
        val rgbCoreBase = if (isFlatPlateau) bgFloor else minVal
        val rgbCoreFloor = if (peak > rgbCoreBase) {
            rgbCoreBase + ((peak - rgbCoreBase) * CORE_MEAN_FLOOR_FRAC).toInt()
        } else {
            rgbCoreBase
        }
        var sumR = 0
        var sumG = 0
        var sumB = 0
        var rgbCoreCount = 0
        for (i in 0 until count) {
            if (gridSamples[i] >= rgbCoreFloor) {
                val rgb = gridRgbSamples[i]
                sumR += (rgb ushr 16) and 0xFF
                sumG += (rgb ushr 8) and 0xFF
                sumB += rgb and 0xFF
                rgbCoreCount++
            }
        }
        if (rgbCoreCount > 0) {
            val rgbMinCoreCount = max(1, (count * effectiveMinCoreFrac).toInt())
            val rgbDenom = max(rgbCoreCount, rgbMinCoreCount)
            val missing = rgbDenom - rgbCoreCount
            val bgRByte = (bgR * 255f).toInt().coerceIn(0, 255)
            val bgGByte = (bgG * 255f).toInt().coerceIn(0, 255)
            val bgBByte = (bgB * 255f).toInt().coerceIn(0, 255)
            val inv = 1f / (rgbDenom * 255f)
            val rawR = ((sumR + missing * bgRByte) * inv).coerceIn(0f, 1f)
            val rawG = ((sumG + missing * bgGByte) * inv).coerceIn(0f, 1f)
            val rawB = ((sumB + missing * bgBByte) * inv).coerceIn(0f, 1f)
            rawReds[slotIdx] = rawR
            rawGreens[slotIdx] = rawG
            rawBlues[slotIdx] = rawB
            netReds[slotIdx] = (rawR - bgR).coerceIn(0f, 1f)
            netGreens[slotIdx] = (rawG - bgG).coerceIn(0f, 1f)
            netBlues[slotIdx] = (rawB - bgB).coerceIn(0f, 1f)
        } else {
            setMonochromeColorChannels(slotIdx, 0f, 0f)
        }

        return netVal
    }

    private fun updateAndResolveMinCoreFrac(
        slotIdx: Int,
        coreCount: Int,
        totalCount: Int,
        peakNetByte: Int,
    ): Float {
        val coreFrac = coreCount.toFloat() / totalCount.toFloat()
        if (peakNetByte >= 28) {
            val curRef = slotRefCoreFrac[slotIdx]
            if (coreFrac > curRef) {
                val attacked = curRef * 0.25f + coreFrac * 0.75f
                slotRefCoreFrac[slotIdx] = if (coreFrac >= 0.85f) {
                    max(attacked, coreFrac * 0.96f)
                } else {
                    attacked
                }
            } else if (coreFrac >= curRef * 0.70f) {
                slotRefCoreFrac[slotIdx] = curRef * 0.96f + coreFrac * 0.04f
            } else {
                // Very slow decay so transient rolling-shutter partial frames never drag down a
                // flat-top tile's calibrated fill area, while sustained zoom-out still adapts.
                slotRefCoreFrac[slotIdx] = curRef * 0.992f + coreFrac * 0.008f
            }
        }
        return max(ADAPTIVE_MIN_CORE_AREA_FRAC, slotRefCoreFrac[slotIdx] * 0.95f)
    }

    companion object {
        const val DEFAULT_SLOT_COUNT = 4
        const val MULTI_SLOT_ALONG_AXIS_SCALE = 0.65f
        private const val GRID_STEPS = 6
        private const val CORE_MEAN_FLOOR_FRAC = 0.48f
        private const val ADAPTIVE_HALO_FLOOR_FRAC = 0.15f
        private const val ADAPTIVE_MIN_CORE_AREA_FRAC = 0.08f
    }
}
