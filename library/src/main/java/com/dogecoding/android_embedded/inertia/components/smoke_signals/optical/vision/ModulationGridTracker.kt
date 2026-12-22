package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision

import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.HIGH_DIFF_FRESHNESS_NS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.LOCALIZED_FLICKER_RESET_NS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MAX_CANDIDATE_PEAKS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_FLASH_DIFF
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_MOD_SPAN
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MOD_ENVELOPE_TAU_MS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MOD_IDLE_RESET_NS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.WIDE_MODULATION_MAX_FRAC_DEFAULT
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Maintains the downsampled (~160x120) always-on viewport luminance, slow background EMA,
 * decaying per-cell modulation envelopes (`[modMinGrid, modMaxGrid]`), and crisp HIGH-frame
 * discovery snapshots (`lastHighDiffGrid`).
 *
 * Also provides grid sampling and connected-component / local-maxima peak extraction over the
 * downsampled grids without per-frame allocations.
 */
internal class ModulationGridTracker {

    var gridW = 0
        private set
    var gridH = 0
        private set
    var gridStep = 1
        private set

    var rawGrid = FloatArray(0)
        private set
    var bgGrid = FloatArray(0)
        private set
    var diffGrid = FloatArray(0)
        private set
    var modMinGrid = FloatArray(0)
        private set
    var modMaxGrid = FloatArray(0)
        private set
    var lastHighDiffGrid = FloatArray(0)
        private set
    var visitedGrid = BooleanArray(0)
        private set
    var bfsQueue = IntArray(0)
        private set

    var bgFramesInitialized = 0
        private set
    var modInitialized = false
        private set
    var lastModTimestampNs = 0L
        private set
    private var lastModActivityNs = 0L
    var lastHighDiffTimestampNs = 0L
        private set
    var lastHighDiffMax = 0f
        private set
    private var localizedFlickerState = 0 // 0 = unknown, 1 = HIGH, -1 = LOW
    var localizedFlickerEdges = 0
        private set
    private var localizedFlickerLastEdgeNs = 0L
    var lastGlobalDiscoveryBrightness: Float? = null
        private set
    var lastFrameWasWideOpposingMotionWake: Boolean = false
        private set

    fun reset() {
        bgFramesInitialized = 0
        modInitialized = false
        lastModTimestampNs = 0L
        lastModActivityNs = 0L
        lastHighDiffTimestampNs = 0L
        lastHighDiffMax = 0f
        localizedFlickerState = 0
        localizedFlickerEdges = 0
        localizedFlickerLastEdgeNs = 0L
        lastGlobalDiscoveryBrightness = null
        lastFrameWasWideOpposingMotionWake = false
    }

    fun resetBackground() {
        bgFramesInitialized = 0
    }

    fun ensureGridBuffers(uprightW: Int, uprightH: Int) {
        val targetStep = max(1, min(uprightW, uprightH) / 120)
        val newW = (uprightW / targetStep).coerceAtLeast(16)
        val newH = (uprightH / targetStep).coerceAtLeast(16)
        if (newW != gridW || newH != gridH || targetStep != gridStep) {
            gridW = newW
            gridH = newH
            gridStep = targetStep
            val size = gridW * gridH
            rawGrid = FloatArray(size)
            bgGrid = FloatArray(size)
            diffGrid = FloatArray(size)
            modMinGrid = FloatArray(size)
            modMaxGrid = FloatArray(size)
            lastHighDiffGrid = FloatArray(size)
            visitedGrid = BooleanArray(size)
            bfsQueue = IntArray(size)
            reset()
        }
    }

    /**
     * Tracks per-cell decaying luminance envelopes `[modMinGrid, modMaxGrid]` across the entire
     * downsampled viewport so Discovery v5 is always listening regardless of lamp position, LED
     * count, or current lock state. Also snapshots [lastHighDiffGrid] on crisp HIGH discovery
     * frames so validated discovery locks can snap onto the exact lane layout immediately.
     */
    fun updateModulationGrid(
        frame: LuminanceFrame,
        wideModulationMaxFraction: Float = WIDE_MODULATION_MAX_FRAC_DEFAULT,
    ) {
        ensureGridBuffers(frame.uprightWidth, frame.uprightHeight)
        lastFrameWasWideOpposingMotionWake = false

        val step = gridStep
        val w = gridW
        val h = gridH
        val size = w * h

        if (!modInitialized) {
            var idx = 0
            for (gy in 0 until h) {
                val uy = gy * step
                for (gx in 0 until w) {
                    val cur = frame.sampleUprightPeakChannel(gx * step, uy).toFloat()
                    rawGrid[idx] = cur
                    modMinGrid[idx] = cur
                    modMaxGrid[idx] = cur
                    lastHighDiffGrid[idx] = 0f
                    idx++
                }
            }
            modInitialized = true
            lastModTimestampNs = frame.timestampNs
            lastGlobalDiscoveryBrightness = null
            return
        }

        val dtMs = if (lastModTimestampNs > 0L && frame.timestampNs > lastModTimestampNs) {
            ((frame.timestampNs - lastModTimestampNs) / 1_000_000f).coerceIn(1f, 200f)
        } else {
            16.67f
        }
        lastModTimestampNs = frame.timestampNs

        val decayAlpha = (dtMs / MOD_ENVELOPE_TAU_MS).coerceIn(0.01f, 0.35f)
        var maxSpan = 0f
        var maxAbsDelta = 0f
        var modCellCount = 0
        var posDeltaCells = 0
        var negDeltaCells = 0
        var idx = 0
        for (gy in 0 until h) {
            val uy = gy * step
            for (gx in 0 until w) {
                val prev = rawGrid[idx]
                val cur = frame.sampleUprightPeakChannel(gx * step, uy).toFloat()
                rawGrid[idx] = cur

                val delta = cur - prev
                val absDelta = abs(delta)
                if (absDelta > maxAbsDelta) maxAbsDelta = absDelta
                if (delta >= MIN_FLASH_DIFF * 0.5f) {
                    posDeltaCells++
                } else if (delta <= -MIN_FLASH_DIFF * 0.5f) {
                    negDeltaCells++
                }

                var lo = modMinGrid[idx]
                var hi = modMaxGrid[idx]
                lo = if (cur < lo) cur else lo + (cur - lo) * decayAlpha
                hi = if (cur > hi) cur else hi + (cur - hi) * decayAlpha
                modMinGrid[idx] = lo
                modMaxGrid[idx] = hi

                val span = hi - lo
                if (span > maxSpan) maxSpan = span
                if (span >= MIN_MOD_SPAN) modCellCount++
                idx++
            }
        }

        if (maxAbsDelta >= MIN_MOD_SPAN * 0.5f) {
            lastModActivityNs = frame.timestampNs
        } else if (lastModActivityNs > 0L &&
            (frame.timestampNs - lastModActivityNs) >= MOD_IDLE_RESET_NS
        ) {
            for (i in 0 until size) {
                modMinGrid[i] = rawGrid[i]
                modMaxGrid[i] = rawGrid[i]
            }
            lastGlobalDiscoveryBrightness = null
            localizedFlickerState = 0
            localizedFlickerEdges = 0
            return
        }

        if (maxSpan < MIN_MOD_SPAN || modCellCount == 0) {
            lastGlobalDiscoveryBrightness = null
            localizedFlickerState = 0
            localizedFlickerEdges = 0
            return
        }

        val isWideModulation = modCellCount > (size * wideModulationMaxFraction).toInt()
        val maxMove = max(posDeltaCells, negDeltaCells)
        val minMove = min(posDeltaCells, negDeltaCells)
        val hasWideOpposingWake = (posDeltaCells + negDeltaCells) > (size * 0.14f).toInt() &&
            minMove > max(4, maxMove / 4)
        lastFrameWasWideOpposingMotionWake = hasWideOpposingWake ||
            (isWideModulation && maxMove > 0 && minMove > max(4, maxMove / 6))
        if (isWideModulation) {
            // Reject whole-scene camera pans (opposing bright + dark wakes), while allowing
            // close-up full-frame lamps whose pixels modulate unidirectionally in phase.
            if (maxMove > 0 && minMove > max(4, maxMove / 6)) {
                lastGlobalDiscoveryBrightness = null
                localizedFlickerState = 0
                localizedFlickerEdges = 0
                return
            }
        }

        val activeSpanThr = max(MIN_MOD_SPAN, maxSpan * 0.38f)
        val coreSpanThr = max(MIN_MOD_SPAN, maxSpan * 0.62f)
        var wSum = 0f
        var highFracSum = 0f
        var activeCells = 0
        var coreWSum = 0f
        var coreRawSum = 0f
        for (i in 0 until size) {
            val lo = modMinGrid[i]
            val hi = modMaxGrid[i]
            val span = hi - lo
            if (span < activeSpanThr) continue
            val excess = (rawGrid[i] - lo).coerceAtLeast(0f)
            wSum += span
            highFracSum += (excess / span).coerceIn(0f, 1f) * span
            activeCells++
            if (span >= coreSpanThr) {
                coreWSum += span
                coreRawSum += rawGrid[i] * span
            }
        }

        if (activeCells == 0 || wSum <= 0f) {
            lastGlobalDiscoveryBrightness = null
            localizedFlickerState = 0
            localizedFlickerEdges = 0
            return
        }

        val avgHighFrac = highFracSum / wSum
        var devSum = 0f
        for (i in 0 until size) {
            val lo = modMinGrid[i]
            val span = modMaxGrid[i] - lo
            if (span < activeSpanThr) continue
            val frac = ((rawGrid[i] - lo) / span).coerceIn(0f, 1f)
            devSum += abs(frac - avgHighFrac) * span
        }
        val meanAbsDev = devSum / wSum
        val strongUnidirectionalStep = maxMove >= activeCells / 4 &&
            minMove <= max(2, maxMove / 8)
        if (isWideModulation) {
            if (meanAbsDev > 0.24f && !strongUnidirectionalStep) {
                lastGlobalDiscoveryBrightness = null
                localizedFlickerState = 0
                localizedFlickerEdges = 0
                return
            }
        }

        // Report raw luminance of the core modulating pixels (not excess over the fast-decaying
        // modMinGrid, which drifts downward across the first second of 3-level OFF->HIGH<->LOW
        // bursts and gets diluted by dim wall/halo pixels).
        lastGlobalDiscoveryBrightness = if (coreWSum > 0f) {
            ((coreRawSum / coreWSum) / 255f).coerceIn(0f, 1f)
        } else {
            null
        }

        val hasOpposingMotionWake = maxMove >= 4 && minMove > max(2, maxMove / 4)
        if (isWideModulation) {
            localizedFlickerState = 0
            localizedFlickerEdges = 0
        } else {
            if (localizedFlickerLastEdgeNs > 0L &&
                (frame.timestampNs - localizedFlickerLastEdgeNs) > LOCALIZED_FLICKER_RESET_NS
            ) {
                localizedFlickerState = 0
                localizedFlickerEdges = 0
            }
            val coherentLocalized = !hasOpposingMotionWake &&
                (meanAbsDev <= 0.24f || strongUnidirectionalStep)
            if (coherentLocalized) {
                val targetState = when {
                    avgHighFrac >= 0.65f -> 1
                    avgHighFrac <= 0.35f -> -1
                    else -> 0
                }
                if (targetState != 0 && targetState != localizedFlickerState) {
                    localizedFlickerState = targetState
                    localizedFlickerEdges++
                    localizedFlickerLastEdgeNs = frame.timestampNs
                }
            }
        }

        // Only snapshot spatial lastHighDiffGrid for localized sources (<= 28% of viewport) so a
        // full-frame diffused glow decodes via global discovery without falsely locking a cutout.
        if (!isWideModulation && avgHighFrac >= 0.62f && !hasOpposingMotionWake) {
            var maxHigh = 0f
            for (i in 0 until size) {
                val lo = modMinGrid[i]
                val span = modMaxGrid[i] - lo
                val v = if (span >= activeSpanThr * 0.65f) {
                    (rawGrid[i] - lo).coerceAtLeast(0f)
                } else {
                    0f
                }
                lastHighDiffGrid[i] = v
                if (v > maxHigh) maxHigh = v
            }
            if (maxHigh >= MIN_MOD_SPAN) {
                lastHighDiffTimestampNs = frame.timestampNs
                lastHighDiffMax = maxHigh
            }
        }
    }

    /**
     * Advances the slow background EMA (`bgGrid`) and computes positive temporal flash deltas
     * into `diffGrid`. Returns `null` on the first initialization frame so static frame 0 never
     * triggers a flash lock.
     */
    fun updateFlashDiff(frame: LuminanceFrame): FlashDiffSummary? {
        if (lastModTimestampNs != frame.timestampNs) {
            updateModulationGrid(frame)
        }
        ensureGridBuffers(frame.uprightWidth, frame.uprightHeight)

        val size = gridW * gridH
        if (bgFramesInitialized == 0) {
            for (i in 0 until size) {
                bgGrid[i] = rawGrid[i]
                diffGrid[i] = 0f
            }
            bgFramesInitialized = 1
            return null
        }

        var maxDiff = 0f
        var brightPixelCount = 0
        var negDiffPixelCount = 0
        for (i in 0 until size) {
            val cur = rawGrid[i]
            val bg = bgGrid[i]
            val d = cur - bg
            val posDiff = if (d > 0f) d else 0f
            diffGrid[i] = posDiff
            if (posDiff > maxDiff) maxDiff = posDiff
            if (posDiff >= MIN_FLASH_DIFF) brightPixelCount++
            if (d <= -MIN_FLASH_DIFF) negDiffPixelCount++

            // Slow background adaptation; freeze adaptation on bright flashing LEDs so a
            // training pulse stays crisp against static room clutter & white PCBs.
            val alpha = if (posDiff >= MIN_FLASH_DIFF) 0.015f else 0.10f
            bgGrid[i] = bg + (cur - bg) * alpha
        }
        bgFramesInitialized++
        return FlashDiffSummary(maxDiff, brightPixelCount, negDiffPixelCount)
    }

    fun isModGridFresh(timestampNs: Long): Boolean =
        modInitialized && lastModTimestampNs == timestampNs

    fun hasFreshHighDiff(timestampNs: Long): Boolean =
        lastHighDiffTimestampNs > 0L &&
            (timestampNs - lastHighDiffTimestampNs) <= HIGH_DIFF_FRESHNESS_NS &&
            lastHighDiffMax >= MIN_MOD_SPAN &&
            gridW > 0 && gridH > 0 &&
            lastHighDiffGrid.size == gridW * gridH

    fun isModelModulatingInDiscovery(model: StripModel): Boolean {
        var modulating = 0
        val minRequired = max(MIN_MOD_SPAN * 0.65f, lastHighDiffMax * 0.25f)
        for (i in 0 until model.slotCount) {
            if (sampleHighDiffAt(model.slotX[i], model.slotY[i]) >= minRequired) {
                modulating++
            }
        }
        val requiredSlots = if (model.slotCount <= 4) {
            model.slotCount
        } else {
            max(model.slotCount - 1, (model.slotCount * 85 + 99) / 100)
        }
        return modulating >= requiredSlots
    }

    fun sampleHighDiffAt(ux: Float, uy: Float): Float {
        if (gridW <= 0 || gridH <= 0 || lastHighDiffGrid.isEmpty()) return 0f
        val gx0 = (ux / gridStep).toInt().coerceIn(0, gridW - 1)
        val gy0 = (uy / gridStep).toInt().coerceIn(0, gridH - 1)
        val gx1 = (gx0 + 1).coerceAtMost(gridW - 1)
        val gy1 = (gy0 + 1).coerceAtMost(gridH - 1)
        return max(
            max(lastHighDiffGrid[gy0 * gridW + gx0], lastHighDiffGrid[gy0 * gridW + gx1]),
            max(lastHighDiffGrid[gy1 * gridW + gx0], lastHighDiffGrid[gy1 * gridW + gx1]),
        )
    }

    fun sampleModSpanAt(ux: Float, uy: Float): Float {
        if (!modInitialized || gridW <= 0 || gridH <= 0 || modMaxGrid.isEmpty()) return 0f
        val gx0 = (ux / gridStep).toInt().coerceIn(0, gridW - 1)
        val gy0 = (uy / gridStep).toInt().coerceIn(0, gridH - 1)
        val gx1 = (gx0 + 1).coerceAtMost(gridW - 1)
        val gy1 = (gy0 + 1).coerceAtMost(gridH - 1)
        val i00 = gy0 * gridW + gx0
        val i10 = gy0 * gridW + gx1
        val i01 = gy1 * gridW + gx0
        val i11 = gy1 * gridW + gx1
        val s00 = modMaxGrid[i00] - modMinGrid[i00]
        val s10 = modMaxGrid[i10] - modMinGrid[i10]
        val s01 = modMaxGrid[i01] - modMinGrid[i01]
        val s11 = modMaxGrid[i11] - modMinGrid[i11]
        return max(max(s00, s10), max(s01, s11)).coerceAtLeast(0f)
    }

    /**
     * Searches the downsampled modulation grid within [maxDistPx] of `(refX, refY)` for the
     * strongest nearby actively modulating bright cell cluster, writing its upright pixel
     * coordinates into `[outXy[0], outXy[1]]`.
     *
     * Static bright distractors have `modSpan < minModSpan` and are excluded, and whole-scene
     * camera pans ([lastFrameWasWideOpposingMotionWake]) are ignored.
     */
    fun findNearestModulatingBrightPeak(
        refX: Float,
        refY: Float,
        maxDistPx: Float,
        minModSpan: Float,
        minBrightExcess: Float,
        outXy: FloatArray,
    ): Boolean {
        if (!modInitialized || gridW <= 0 || gridH <= 0 || lastFrameWasWideOpposingMotionWake) {
            return false
        }
        val step = gridStep.toFloat()
        val refGx = refX / step
        val refGy = refY / step
        val maxDistGrid = (maxDistPx / step).coerceAtLeast(1f)
        val maxDistGridSq = maxDistGrid * maxDistGrid
        val gxMin = (refGx - maxDistGrid).toInt().coerceIn(0, gridW - 1)
        val gxMax = (refGx + maxDistGrid).toInt().coerceIn(0, gridW - 1)
        val gyMin = (refGy - maxDistGrid).toInt().coerceIn(0, gridH - 1)
        val gyMax = (refGy + maxDistGrid).toInt().coerceIn(0, gridH - 1)

        val distScalePx = max(40f, maxDistPx * 0.35f)
        var bestScore = 0f
        var bestGx = -1
        var bestGy = -1

        for (gy in gyMin..gyMax) {
            val dyG = gy - refGy
            val dySq = dyG * dyG
            val row = gy * gridW
            for (gx in gxMin..gxMax) {
                val dxG = gx - refGx
                val dSq = dxG * dxG + dySq
                if (dSq > maxDistGridSq) continue
                val idx = row + gx
                val lo = modMinGrid[idx]
                val hi = modMaxGrid[idx]
                val span = hi - lo
                if (span < minModSpan) continue
                val excess = rawGrid[idx] - lo
                if (excess < minBrightExcess || excess < span * 0.45f) continue
                val distPx = hypot(dxG.toDouble(), dyG.toDouble()).toFloat() * step
                val score = excess / (1f + distPx / distScalePx)
                if (score > bestScore) {
                    bestScore = score
                    bestGx = gx
                    bestGy = gy
                }
            }
        }

        if (bestGx < 0 || bestGy < 0) return false

        // Refine to a 5x5 modulation-weighted centroid around the winning peak cell.
        val cxMin = (bestGx - 2).coerceAtLeast(0)
        val cxMax = (bestGx + 2).coerceAtMost(gridW - 1)
        val cyMin = (bestGy - 2).coerceAtLeast(0)
        val cyMax = (bestGy + 2).coerceAtMost(gridH - 1)
        val minLocalSpan = minModSpan * 0.70f
        val minLocalExcess = minBrightExcess * 0.55f
        var wSum = 0f
        var xSum = 0f
        var ySum = 0f
        for (gy in cyMin..cyMax) {
            val row = gy * gridW
            for (gx in cxMin..cxMax) {
                val idx = row + gx
                val lo = modMinGrid[idx]
                val span = modMaxGrid[idx] - lo
                if (span < minLocalSpan) continue
                val excess = rawGrid[idx] - lo
                if (excess < minLocalExcess) continue
                wSum += excess
                xSum += gx * excess
                ySum += gy * excess
            }
        }
        if (wSum > 0f) {
            outXy[0] = (xSum / wSum) * step
            outXy[1] = (ySum / wSum) * step
        } else {
            outXy[0] = bestGx * step
            outXy[1] = bestGy * step
        }
        return true
    }

    fun sampleModMinAt(ux: Float, uy: Float): Float {
        if (gridW <= 0 || gridH <= 0 || modMinGrid.isEmpty()) return 0f
        val gx = (ux / gridStep).toInt().coerceIn(0, gridW - 1)
        val gy = (uy / gridStep).toInt().coerceIn(0, gridH - 1)
        return modMinGrid[gy * gridW + gx]
    }

    fun sampleModMinPerp(
        cx: Float,
        cy: Float,
        perpX: Float,
        perpY: Float,
        pitchPx: Float,
    ): Float {
        val d1 = (pitchPx * 0.95f).coerceAtLeast(4f)
        val d2 = (pitchPx * 1.35f).coerceAtLeast(6f)
        val s0 = sampleModMinAt(cx + perpX * d1, cy + perpY * d1)
        val s1 = sampleModMinAt(cx - perpX * d1, cy - perpY * d1)
        val s2 = sampleModMinAt(cx + perpX * d2, cy + perpY * d2)
        val s3 = sampleModMinAt(cx - perpX * d2, cy - perpY * d2)
        var min1 = 255f
        var min2 = 255f
        val arr = floatArrayOf(s0, s1, s2, s3)
        for (v in arr) {
            if (v <= min1) {
                min2 = min1
                min1 = v
            } else if (v < min2) {
                min2 = v
            }
        }
        return (min1 + min2) * 0.5f
    }

    fun samplePreFlashBg(ux: Float, uy: Float): Float {
        if (gridW <= 0 || gridH <= 0 || bgGrid.isEmpty()) return 0f
        val fx = (ux / gridStep).coerceIn(0f, (gridW - 1).toFloat())
        val fy = (uy / gridStep).coerceIn(0f, (gridH - 1).toFloat())
        val gx0 = fx.toInt().coerceIn(0, gridW - 1)
        val gy0 = fy.toInt().coerceIn(0, gridH - 1)
        val gx1 = (gx0 + 1).coerceAtMost(gridW - 1)
        val gy1 = (gy0 + 1).coerceAtMost(gridH - 1)
        return max(
            max(bgGrid[gy0 * gridW + gx0], bgGrid[gy0 * gridW + gx1]),
            max(bgGrid[gy1 * gridW + gx0], bgGrid[gy1 * gridW + gx1]),
        )
    }

    /**
     * Samples the pre-flash background luminance at the inter-slot gap(s) adjacent to [slotIndex].
     * On an unlit white PCB strip, the gap matches the slot (`~140`); on a LOW-pedestal strip,
     * the gap is dark (`~10`) while the slot is LOW (`~60`), preventing pedestal erasure.
     */
    fun samplePreFlashGapBg(
        xs: FloatArray,
        ys: FloatArray,
        slotIndex: Int,
        slotCount: Int,
    ): Float {
        val lastSlot = slotCount - 1
        val leftGap = if (slotIndex > 0) {
            samplePreFlashBg((xs[slotIndex - 1] + xs[slotIndex]) * 0.5f, (ys[slotIndex - 1] + ys[slotIndex]) * 0.5f)
        } else {
            Float.MAX_VALUE
        }
        val rightGap = if (slotIndex < lastSlot) {
            samplePreFlashBg((xs[slotIndex] + xs[slotIndex + 1]) * 0.5f, (ys[slotIndex] + ys[slotIndex + 1]) * 0.5f)
        } else {
            Float.MAX_VALUE
        }
        val gapBg = min(leftGap, rightGap)
        return if (gapBg < Float.MAX_VALUE * 0.5f) gapBg else samplePreFlashBg(xs[slotIndex], ys[slotIndex])
    }

    /**
     * Estimates the average inter-slot midpoint-to-peak contrast ratio on a downsampled diff [grid]
     * (`0f` = crisp separated bare LEDs, `> 0.35f` = diffused continuous bar with optical overlap).
     */
    fun measureGridInterSlotValleyRatio(model: StripModel, grid: FloatArray): Float {
        if (model.slotCount < 2 || gridW <= 0 || gridH <= 0 || grid.size < gridW * gridH) return 0f
        var slotSum = 0f
        var midSum = 0f
        val lastSlot = model.lastSlot
        for (g in 0 until lastSlot) {
            val x0 = model.slotX[g]
            val y0 = model.slotY[g]
            val x1 = model.slotX[g + 1]
            val y1 = model.slotY[g + 1]
            val s0 = sampleGridAtUpright(grid, x0, y0).coerceAtLeast(0f)
            val s1 = sampleGridAtUpright(grid, x1, y1).coerceAtLeast(0f)
            val m0 = sampleGridAtUpright(grid, x0 + (x1 - x0) * 0.42f, y0 + (y1 - y0) * 0.42f).coerceAtLeast(0f)
            val m1 = sampleGridAtUpright(grid, (x0 + x1) * 0.5f, (y0 + y1) * 0.5f).coerceAtLeast(0f)
            val m2 = sampleGridAtUpright(grid, x0 + (x1 - x0) * 0.58f, y0 + (y1 - y0) * 0.58f).coerceAtLeast(0f)
            slotSum += (s0 + s1) * 0.5f
            midSum += min(m1, min(m0, m2))
        }
        return if (slotSum > 1f) (midSum / slotSum).coerceIn(0f, 1f) else 0f
    }

    fun sampleGridAtUpright(grid: FloatArray, ux: Float, uy: Float): Float {
        val fx = (ux / gridStep).coerceIn(0f, (gridW - 1).toFloat())
        val fy = (uy / gridStep).coerceIn(0f, (gridH - 1).toFloat())
        val x0 = fx.toInt()
        val y0 = fy.toInt()
        val x1 = min(x0 + 1, gridW - 1)
        val y1 = min(y0 + 1, gridH - 1)
        val tx = fx - x0
        val ty = fy - y0
        val v00 = grid[y0 * gridW + x0]
        val v10 = grid[y0 * gridW + x1]
        val v01 = grid[y1 * gridW + x0]
        val v11 = grid[y1 * gridW + x1]
        val top = v00 + (v10 - v00) * tx
        val bot = v01 + (v11 - v01) * tx
        return top + (bot - top) * ty
    }

    /**
     * Extracts connected bright components from [grid] above [threshold], computing each
     * component's intensity-weighted centroid `(cx, cy)` and peak contrast. Rejects oversized
     * glare/surface patches (`count > maxBlobCells`).
     */
    fun extractBrightComponents(
        grid: FloatArray,
        threshold: Float,
        maxBlobCells: Int,
    ): List<Peak> {
        val w = gridW
        val h = gridH
        val size = w * h
        visitedGrid.fill(false)

        val components = ArrayList<Peak>(32)

        for (startIdx in 0 until size) {
            if (visitedGrid[startIdx] || grid[startIdx] < threshold) continue

            var head = 0
            var tail = 0
            bfsQueue[tail++] = startIdx
            visitedGrid[startIdx] = true

            var count = 0
            var wSum = 0f
            var xSum = 0f
            var ySum = 0f
            var peakDiff = 0f

            while (head < tail) {
                val cur = bfsQueue[head++]
                val cx = cur % w
                val cy = cur / w
                val wt = grid[cur]
                count++
                wSum += wt
                xSum += cx * wt
                ySum += cy * wt
                if (wt > peakDiff) peakDiff = wt

                if (cx > 0 && !visitedGrid[cur - 1] && grid[cur - 1] >= threshold) {
                    visitedGrid[cur - 1] = true
                    bfsQueue[tail++] = cur - 1
                }
                if (cx + 1 < w && !visitedGrid[cur + 1] && grid[cur + 1] >= threshold) {
                    visitedGrid[cur + 1] = true
                    bfsQueue[tail++] = cur + 1
                }
                if (cy > 0 && !visitedGrid[cur - w] && grid[cur - w] >= threshold) {
                    visitedGrid[cur - w] = true
                    bfsQueue[tail++] = cur - w
                }
                if (cy + 1 < h && !visitedGrid[cur + w] && grid[cur + w] >= threshold) {
                    visitedGrid[cur + w] = true
                    bfsQueue[tail++] = cur + w
                }
            }

            if (count in 1..maxBlobCells && wSum > 0f) {
                components.add(Peak(xSum / wSum, ySum / wSum, peakDiff))
            }
        }

        if (components.size > 1) {
            components.sortByDescending { it.diff }
        }
        return if (components.size > MAX_CANDIDATE_PEAKS) {
            components.subList(0, MAX_CANDIDATE_PEAKS)
        } else {
            components
        }
    }

    fun extractLocalMaximaPeaks(grid: FloatArray, threshold: Float): List<Peak> {
        val w = gridW
        val h = gridH
        val peaks = ArrayList<Peak>(32)

        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val v = grid[row + x]
                if (v < threshold) continue
                // Strict/weak 3x3 local maximum check + real prominence over the 3x3 floor so
                // 1-2 unit sensor noise on flat-top clipped squares cannot spawn fake sub-peaks.
                val nL = grid[row + x - 1]
                val nR = grid[row + x + 1]
                val nT = grid[row - w + x]
                val nB = grid[row + w + x]
                val nTL = grid[row - w + x - 1]
                val nTR = grid[row - w + x + 1]
                val nBL = grid[row + w + x - 1]
                val nBR = grid[row + w + x + 1]
                if (v >= nL && v > nR && v >= nT && v > nB &&
                    v >= nTL && v >= nTR && v >= nBL && v >= nBR
                ) {
                    // Require genuine 2D peak prominence on BOTH sides of BOTH axes within 2 grid
                    // cells. This preserves 1x1, 2x2, and 3x3 point/bloomed LEDs while completely
                    // rejecting flat-top square edges and corners (at any rotation angle) with
                    // sensor noise, which always remain flat along at least one inward cardinal ray.
                    val dropL = max(v - nL, if (x >= 2) v - grid[row + x - 2] else 0f)
                    val dropR = max(v - nR, if (x + 2 < w) v - grid[row + x + 2] else 0f)
                    val dropT = max(v - nT, if (y >= 2) v - grid[row - 2 * w + x] else 0f)
                    val dropB = max(v - nB, if (y + 2 < h) v - grid[row + 2 * w + x] else 0f)
                    val minDrop = max(3f, v * 0.02f)
                    if (min(dropL, dropR) < minDrop || min(dropT, dropB) < minDrop) continue
                    // 3x3 weighted sub-grid centroid
                    var wSum = 0f
                    var xSum = 0f
                    var ySum = 0f
                    for (dy in -1..1) {
                        val r = (y + dy) * w
                        for (dx in -1..1) {
                            val wt = (grid[r + x + dx] - threshold * 0.5f).coerceAtLeast(0f)
                            wSum += wt
                            xSum += (x + dx) * wt
                            ySum += (y + dy) * wt
                        }
                    }
                    val cx = if (wSum > 0f) xSum / wSum else x.toFloat()
                    val cy = if (wSum > 0f) ySum / wSum else y.toFloat()
                    peaks.add(Peak(cx, cy, v))
                }
            }
        }

        if (peaks.size <= 1) return peaks
        peaks.sortByDescending { it.diff }

        // Non-maximum suppression within 1.6 grid cells so wide LEDs stay a single peak while
        // bare adjacent 2-LED pairs at moderate distance remain distinguishable.
        val merged = ArrayList<Peak>(min(peaks.size, MAX_CANDIDATE_PEAKS))
        for (p in peaks) {
            var tooClose = false
            for (kept in merged) {
                val dx = p.x - kept.x
                val dy = p.y - kept.y
                if (dx * dx + dy * dy < 2.56f) { // 1.6^2
                    tooClose = true
                    break
                }
            }
            if (!tooClose) {
                merged.add(p)
                if (merged.size >= MAX_CANDIDATE_PEAKS) break
            }
        }
        return merged
    }
}
