package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobRegion
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobRole
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.FrameBlobSnapshot
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.LuminanceFrame
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripCutoutQuad

/**
 * Handles shift-invariant cutout brightness/RGB integrals, seek-mode exposure probing,
 * physical-slot-to-logical-lane grouping, and 1D diffuser crosstalk deconvolution.
 */
internal class CutoutFrameSampler {
    val singleCutoutRgbOut = FloatArray(4)

    private val cutoutGridSamples = IntArray(CUTOUT_COMPACT_GRID * CUTOUT_COMPACT_GRID)
    private val cutoutGridPacked = LongArray(CUTOUT_COMPACT_GRID * CUTOUT_COMPACT_GRID)
    private var seekExposureSampleCounter: Int = 0
    private val seekExposureScratch = IntArray(SEEK_EXPOSURE_SAMPLE_COUNT)
    private var scratchDeconvolvedLaneVals = FloatArray(4)

    fun computeAggregateBrightness(snapshot: FrameBlobSnapshot): Float {
        val channels = snapshot.channels
        if (channels.isEmpty()) return 0f
        var sum = 0f
        for (ch in channels) {
            sum += ch.rawLuminance
        }
        return (sum / channels.size).coerceIn(0f, 1f)
    }

    /**
     * Computes a shift-invariant, linear brightness integral across the 1-lane [StripCutoutQuad].
     *
     * - For elongated multi-LED strips pulsing together in 1-lane mode, samples [CUTOUT_STRIP_COLS]
     *   dense columns along the strip axis (`> 2` columns/LED) and linearly averages the top 3 of
     *   [CUTOUT_STRIP_ROWS] perpendicular rows per column. Unlike a per-frame `peak`-chasing
     *   threshold (`coreFloor`), this has zero threshold cliffs, cancels independent per-LED PWM
     *   phases and rolling-shutter scanlines, and stays immune to single-LED die saturation at LOW.
     * - For compact single-LED / round-bulb cutouts, samples a dense
     *   [CUTOUT_COMPACT_GRID]×[CUTOUT_COMPACT_GRID] grid over the inner cutout and linearly
     *   averages the brightest [CUTOUT_COMPACT_TOP_SAMPLES] samples so small distant LEDs retain
     *   high contrast without single-pixel flicker.
     */
    fun sampleSingleLaneCutoutBrightness(
        frame: LuminanceFrame,
        quad: StripCutoutQuad,
    ): Float? {
        val (u0x, u0y) = frame.viewportToUprightNormalized(quad.p0.x, quad.p0.y)
        val (u1x, u1y) = frame.viewportToUprightNormalized(quad.p1.x, quad.p1.y)
        val (u2x, u2y) = frame.viewportToUprightNormalized(quad.p2.x, quad.p2.y)
        val (u3x, u3y) = frame.viewportToUprightNormalized(quad.p3.x, quad.p3.y)

        val uw = frame.uprightWidth.toFloat()
        val uh = frame.uprightHeight.toFloat()
        val lenPx = kotlin.math.hypot(((u1x - u0x) * uw).toDouble(), ((u1y - u0y) * uh).toDouble()).toFloat()
        val perpPx = kotlin.math.hypot(((u3x - u0x) * uw).toDouble(), ((u3y - u0y) * uh).toDouble()).toFloat()

        if (lenPx >= perpPx * 1.6f) {
            var totalSum = 0
            for (c in 0 until CUTOUT_STRIP_COLS) {
                val uFrac = 0.06f + 0.88f * (c.toFloat() / (CUTOUT_STRIP_COLS - 1))
                val topX = u0x + (u1x - u0x) * uFrac
                val topY = u0y + (u1y - u0y) * uFrac
                val botX = u3x + (u2x - u3x) * uFrac
                val botY = u3y + (u2y - u3y) * uFrac

                var m1 = 0
                var m2 = 0
                var m3 = 0
                for (r in 0 until CUTOUT_STRIP_ROWS) {
                    val vFrac = 0.15f + 0.70f * (r.toFloat() / (CUTOUT_STRIP_ROWS - 1))
                    val sx = topX + (botX - topX) * vFrac
                    val sy = topY + (botY - topY) * vFrac
                    val y = frame.sampleNormalizedUprightPeakChannel(sx, sy)
                    if (y >= m1) {
                        m3 = m2
                        m2 = m1
                        m1 = y
                    } else if (y >= m2) {
                        m3 = m2
                        m2 = y
                    } else if (y > m3) {
                        m3 = y
                    }
                }
                totalSum += m1 + m2 + m3
            }
            return (totalSum.toFloat() / (CUTOUT_STRIP_COLS * 3 * 255f)).coerceIn(0f, 1f)
        }

        var count = 0
        for (r in 0 until CUTOUT_COMPACT_GRID) {
            val vFrac = 0.15f + 0.70f * (r.toFloat() / (CUTOUT_COMPACT_GRID - 1))
            val leftX = u0x + (u3x - u0x) * vFrac
            val leftY = u0y + (u3y - u0y) * vFrac
            val rightX = u1x + (u2x - u1x) * vFrac
            val rightY = u1y + (u2y - u1y) * vFrac
            for (c in 0 until CUTOUT_COMPACT_GRID) {
                val uFrac = 0.15f + 0.70f * (c.toFloat() / (CUTOUT_COMPACT_GRID - 1))
                val sx = leftX + (rightX - leftX) * uFrac
                val sy = leftY + (rightY - leftY) * uFrac
                cutoutGridSamples[count++] = frame.sampleNormalizedUprightPeakChannel(sx, sy)
            }
        }
        if (count == 0) return null
        java.util.Arrays.sort(cutoutGridSamples, 0, count)
        val topK = CUTOUT_COMPACT_TOP_SAMPLES.coerceAtMost(count)
        var sum = 0
        for (i in (count - topK) until count) {
            sum += cutoutGridSamples[i]
        }
        return (sum.toFloat() / (topK * 255f)).coerceIn(0f, 1f)
    }

    /**
     * Shift-invariant linear RGB + peak-channel integral across a 1-region [StripCutoutQuad],
     * writing `[meanR, meanG, meanB, meanPeak]` in `[0f, 1f]` into [outRgba].
     */
    fun sampleSingleLaneCutoutRgb(
        frame: LuminanceFrame,
        quad: StripCutoutQuad,
        outRgba: FloatArray = singleCutoutRgbOut,
    ): Boolean {
        val (u0x, u0y) = frame.viewportToUprightNormalized(quad.p0.x, quad.p0.y)
        val (u1x, u1y) = frame.viewportToUprightNormalized(quad.p1.x, quad.p1.y)
        val (u2x, u2y) = frame.viewportToUprightNormalized(quad.p2.x, quad.p2.y)
        val (u3x, u3y) = frame.viewportToUprightNormalized(quad.p3.x, quad.p3.y)

        val uw = frame.uprightWidth.toFloat()
        val uh = frame.uprightHeight.toFloat()
        val lenPx = kotlin.math.hypot(((u1x - u0x) * uw).toDouble(), ((u1y - u0y) * uh).toDouble()).toFloat()
        val perpPx = kotlin.math.hypot(((u3x - u0x) * uw).toDouble(), ((u3y - u0y) * uh).toDouble()).toFloat()

        if (lenPx >= perpPx * 1.6f) {
            var sumPeak = 0
            var sumR = 0
            var sumG = 0
            var sumB = 0
            for (c in 0 until CUTOUT_STRIP_COLS) {
                val uFrac = 0.06f + 0.88f * (c.toFloat() / (CUTOUT_STRIP_COLS - 1))
                val topX = u0x + (u1x - u0x) * uFrac
                val topY = u0y + (u1y - u0y) * uFrac
                val botX = u3x + (u2x - u3x) * uFrac
                val botY = u3y + (u2y - u3y) * uFrac

                var p1 = -1; var p2 = -1; var p3 = -1
                var rgb1 = 0; var rgb2 = 0; var rgb3 = 0
                for (r in 0 until CUTOUT_STRIP_ROWS) {
                    val vFrac = 0.15f + 0.70f * (r.toFloat() / (CUTOUT_STRIP_ROWS - 1))
                    val sx = topX + (botX - topX) * vFrac
                    val sy = topY + (botY - topY) * vFrac
                    val rgb = frame.sampleNormalizedUprightRgb(sx, sy)
                    val rr = (rgb ushr 16) and 0xFF
                    val gg = (rgb ushr 8) and 0xFF
                    val bb = rgb and 0xFF
                    val pk = maxOf(rr, gg, bb)
                    if (pk >= p1) {
                        p3 = p2; rgb3 = rgb2
                        p2 = p1; rgb2 = rgb1
                        p1 = pk; rgb1 = rgb
                    } else if (pk >= p2) {
                        p3 = p2; rgb3 = rgb2
                        p2 = pk; rgb2 = rgb
                    } else if (pk > p3) {
                        p3 = pk; rgb3 = rgb
                    }
                }
                sumPeak += p1 + p2 + p3
                sumR += ((rgb1 ushr 16) and 0xFF) + ((rgb2 ushr 16) and 0xFF) + ((rgb3 ushr 16) and 0xFF)
                sumG += ((rgb1 ushr 8) and 0xFF) + ((rgb2 ushr 8) and 0xFF) + ((rgb3 ushr 8) and 0xFF)
                sumB += (rgb1 and 0xFF) + (rgb2 and 0xFF) + (rgb3 and 0xFF)
            }
            val inv = 1f / (CUTOUT_STRIP_COLS * 3 * 255f)
            outRgba[0] = (sumR * inv).coerceIn(0f, 1f)
            outRgba[1] = (sumG * inv).coerceIn(0f, 1f)
            outRgba[2] = (sumB * inv).coerceIn(0f, 1f)
            outRgba[3] = (sumPeak * inv).coerceIn(0f, 1f)
            return true
        }

        var count = 0
        for (r in 0 until CUTOUT_COMPACT_GRID) {
            val vFrac = 0.15f + 0.70f * (r.toFloat() / (CUTOUT_COMPACT_GRID - 1))
            val leftX = u0x + (u3x - u0x) * vFrac
            val leftY = u0y + (u3y - u0y) * vFrac
            val rightX = u1x + (u2x - u1x) * vFrac
            val rightY = u1y + (u2y - u1y) * vFrac
            for (c in 0 until CUTOUT_COMPACT_GRID) {
                val uFrac = 0.15f + 0.70f * (c.toFloat() / (CUTOUT_COMPACT_GRID - 1))
                val sx = leftX + (rightX - leftX) * uFrac
                val sy = leftY + (rightY - leftY) * uFrac
                val rgb = frame.sampleNormalizedUprightRgb(sx, sy)
                val rr = (rgb ushr 16) and 0xFF
                val gg = (rgb ushr 8) and 0xFF
                val bb = rgb and 0xFF
                val pk = maxOf(rr, gg, bb)
                cutoutGridPacked[count++] = (pk.toLong() shl 24) or (rgb.toLong() and 0xFFFFFFL)
            }
        }
        if (count == 0) return false
        java.util.Arrays.sort(cutoutGridPacked, 0, count)
        val topK = CUTOUT_COMPACT_TOP_SAMPLES.coerceAtMost(count)
        var sumPeak = 0
        var sumR = 0
        var sumG = 0
        var sumB = 0
        for (i in (count - topK) until count) {
            val packed = cutoutGridPacked[i]
            val pk = (packed ushr 24).toInt()
            val rgb = (packed and 0xFFFFFFL).toInt()
            sumPeak += pk
            sumR += (rgb ushr 16) and 0xFF
            sumG += (rgb ushr 8) and 0xFF
            sumB += rgb and 0xFF
        }
        val inv = 1f / (topK * 255f)
        outRgba[0] = (sumR * inv).coerceIn(0f, 1f)
        outRgba[1] = (sumG * inv).coerceIn(0f, 1f)
        outRgba[2] = (sumB * inv).coerceIn(0f, 1f)
        outRgba[3] = (sumPeak * inv).coerceIn(0f, 1f)
        return true
    }

    fun emitSeekExposureHintIfNeeded(
        frame: LuminanceFrame,
        allowAdjust: Boolean,
        onSeekExposureHint: ((peakNorm: Float, medianNorm: Float, allowAdjust: Boolean, timestampNs: Long) -> Unit)?,
    ) {
        val hintCallback = onSeekExposureHint ?: return
        if (!allowAdjust) {
            seekExposureSampleCounter = 0
            hintCallback(0f, 0f, false, frame.timestampNs)
            return
        }
        seekExposureSampleCounter++
        if (seekExposureSampleCounter < SEEK_EXPOSURE_SAMPLE_STRIDE_FRAMES) return
        seekExposureSampleCounter = 0

        val uw = frame.uprightWidth
        val uh = frame.uprightHeight
        if (uw <= 0 || uh <= 0) return

        var idx = 0
        var maxY = 0
        for (gy in 0 until SEEK_EXPOSURE_GRID) {
            val py = ((gy + 0.5f) * uh / SEEK_EXPOSURE_GRID).toInt().coerceIn(0, uh - 1)
            for (gx in 0 until SEEK_EXPOSURE_GRID) {
                val px = ((gx + 0.5f) * uw / SEEK_EXPOSURE_GRID).toInt().coerceIn(0, uw - 1)
                val y = frame.sampleUprightPeakChannel(px, py)
                seekExposureScratch[idx++] = y
                if (y > maxY) maxY = y
            }
        }
        seekExposureScratch.sort(0, idx)
        val medY = seekExposureScratch[idx / 2]
        hintCallback(maxY / 255f, medY / 255f, true, frame.timestampNs)
    }

    fun deconvolveLanesIfNeeded(
        logicalVals: FloatArray,
        laneCount: Int,
        crosstalkAlpha: Float,
    ): FloatArray {
        if (crosstalkAlpha <= 0f || laneCount < 2) return logicalVals
        ensureDeconvolveCapacity(laneCount)
        deconvolveAdjacentLanes(
            src = logicalVals,
            dst = scratchDeconvolvedLaneVals,
            laneCount = laneCount,
            alpha = crosstalkAlpha,
        )
        return scratchDeconvolvedLaneVals
    }

    fun deconvolveInPlaceIfNeeded(
        logicalVals: FloatArray,
        laneCount: Int,
        crosstalkAlpha: Float,
    ) {
        if (crosstalkAlpha <= 0f) return
        ensureDeconvolveCapacity(laneCount)
        deconvolveAdjacentLanes(
            src = logicalVals,
            dst = scratchDeconvolvedLaneVals,
            laneCount = laneCount,
            alpha = crosstalkAlpha,
        )
        System.arraycopy(scratchDeconvolvedLaneVals, 0, logicalVals, 0, laneCount)
    }

    private fun ensureDeconvolveCapacity(laneCount: Int) {
        if (scratchDeconvolvedLaneVals.size < laneCount) {
            scratchDeconvolvedLaneVals = FloatArray(laneCount)
        }
    }

    companion object {
        const val CUTOUT_STRIP_COLS = 40
        const val CUTOUT_STRIP_ROWS = 7
        const val CUTOUT_COMPACT_GRID = 15
        const val CUTOUT_COMPACT_TOP_SAMPLES = 45
        const val SEEK_EXPOSURE_GRID = 8
        const val SEEK_EXPOSURE_SAMPLE_COUNT = SEEK_EXPOSURE_GRID * SEEK_EXPOSURE_GRID
        const val SEEK_EXPOSURE_SAMPLE_STRIDE_FRAMES = 8
        const val CROSSTALK_VALLEY_DEADBAND = 0.30f
        const val CROSSTALK_VALLEY_SPAN = 0.55f
        const val MAX_CROSSTALK_ALPHA = 0.20f

        /**
         * Maps [slotCount] sampled physical LED slots evenly into [laneCount] logical lanes.
         * When `slotCount == laneCount`, copies 1-to-1; when `slotCount > laneCount` (e.g. 4 physical
         * LEDs grouped as 2 lanes of 2 LEDs, or 8 physical LEDs grouped as 4 lanes of 2 LEDs), averages
         * each contiguous group of physical slots into its logical lane.
         */
        fun mapSlotsToLogicalLanes(
            slotVals: FloatArray,
            slotCount: Int,
            logicalOut: FloatArray,
            laneCount: Int,
        ) {
            if (slotCount == laneCount) {
                System.arraycopy(slotVals, 0, logicalOut, 0, laneCount)
                return
            }
            for (l in 0 until laneCount) {
                val start = (l * slotCount) / laneCount
                val end = ((l + 1) * slotCount) / laneCount
                var sum = 0f
                var count = 0
                for (s in start until end) {
                    sum += slotVals[s]
                    count++
                }
                logicalOut[l] = if (count > 0) sum / count else 0f
            }
        }

        fun tagRegionsWithLogicalLanes(
            regions: List<BlobRegion>,
            logicalLaneCount: Int?,
        ): List<BlobRegion> {
            if (logicalLaneCount == null || logicalLaneCount <= 0 || regions.size <= logicalLaneCount) {
                return regions
            }
            var alreadyTagged = true
            for (i in regions.indices) {
                val expectedIdx = if (logicalLaneCount == 1) 0 else (i * logicalLaneCount) / regions.size
                if (regions[i].laneIndex != expectedIdx) {
                    alreadyTagged = false
                    break
                }
            }
            if (alreadyTagged) return regions
            return List(regions.size) { i ->
                val laneIdx = if (logicalLaneCount == 1) 0 else (i * logicalLaneCount) / regions.size
                regions[i].copy(
                    role = BlobRole.forIndex(laneIdx),
                    laneIndex = laneIdx,
                    label = if (logicalLaneCount == 1) "1L" else "L$laneIdx",
                )
            }
        }

        /**
         * Maps an ALL-HIGH inter-slot valley-to-peak contrast ratio to a bounded 1D neighbor
         * crosstalk subtraction factor `alpha in [0f, 0.20f]`. Returns `0f` for bare separated
         * LEDs (`valleyRatio <= 0.30f`) so bare-strip sampling is completely untouched.
         */
        fun estimateDiffuserCrosstalkAlpha(valleyToPeakRatio: Float): Float {
            if (!valleyToPeakRatio.isFinite() || valleyToPeakRatio <= CROSSTALK_VALLEY_DEADBAND) {
                return 0f
            }
            val frac = ((valleyToPeakRatio - CROSSTALK_VALLEY_DEADBAND) / CROSSTALK_VALLEY_SPAN)
                .coerceIn(0f, 1f)
            return frac * MAX_CROSSTALK_ALPHA
        }

        /**
         * Applies symmetric 1D nearest-neighbor bleed subtraction `dst[i] = max(0, src[i] - alpha*(left+right))`
         * to suppress diffuser optical crosstalk across `HIGH-LOW-HIGH` patterns while keeping
         * strictly positive gain (`1 - 2*alpha >= 0.60`).
         */
        fun deconvolveAdjacentLanes(
            src: FloatArray,
            dst: FloatArray,
            laneCount: Int,
            alpha: Float,
        ) {
            if (alpha <= 1e-4f || laneCount < 2) {
                System.arraycopy(src, 0, dst, 0, laneCount)
                return
            }
            val a = alpha.coerceIn(0f, MAX_CROSSTALK_ALPHA)
            for (l in 0 until laneCount) {
                val left = if (l > 0) src[l - 1] else 0f
                val right = if (l + 1 < laneCount) src[l + 1] else 0f
                dst[l] = (src[l] - a * (left + right)).coerceIn(0f, 1f)
            }
        }
    }
}
