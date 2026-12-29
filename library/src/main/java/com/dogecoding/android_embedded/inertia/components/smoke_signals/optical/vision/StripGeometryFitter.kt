package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision

import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MAX_PERSPECTIVE_C
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MAX_SLOT_COUNT
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_LOCK_SLOT_CONTRAST
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_MOD_SPAN
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_PEDESTAL_SLOT_CONTRAST
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_PEDESTAL_TRACK_CONTRAST
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_UNIFORMITY_RATIO
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Stateless 1D/2D strip geometry math, local centroiding, peak-chain scoring, and full-resolution
 * [StripModel] fitting helpers.
 */
internal object StripGeometryFitter {

    /**
     * Iteratively merges adjacent collinear peaks whose gap is clearly smaller than their
     * immediate neighboring gap(s) (`ratio < 0.72`, perspective-invariant), stopping when no
     * close pair remains or [targetSlotCount] blobs are reached.
     */
    fun coalesceClosePairs(
        sorted: List<Pair<Float, Peak>>,
        targetSlotCount: Int,
    ): CoalescedChain? {
        val work = ArrayList<Pair<Float, Peak>>(sorted)
        val mergedCount = ArrayList<Int>(sorted.size).apply { repeat(sorted.size) { add(1) } }

        while (work.size > targetSlotCount) {
            val gapCount = work.size - 1
            var bestIdx = -1
            var bestRatio = Float.MAX_VALUE

            for (m in 0 until gapCount) {
                // Only merge up to 4 physical LEDs into a single logical blob.
                if (mergedCount[m] + mergedCount[m + 1] > 4) continue
                val g = work[m + 1].first - work[m].first
                if (g <= 0.01f) {
                    bestIdx = m
                    break
                }
                val leftNeighbor = if (m > 0) work[m].first - work[m - 1].first else -1f
                val rightNeighbor = if (m + 1 < gapCount) work[m + 2].first - work[m + 1].first else -1f
                val refNeighbor = when {
                    leftNeighbor > 0f && rightNeighbor > 0f -> (leftNeighbor + rightNeighbor) * 0.5f
                    leftNeighbor > 0f -> leftNeighbor
                    rightNeighbor > 0f -> rightNeighbor
                    else -> continue
                }
                if (refNeighbor <= 0.01f) continue
                val ratio = g / refNeighbor
                if (ratio < 0.72f && ratio < bestRatio) {
                    bestRatio = ratio
                    bestIdx = m
                }
            }

            if (bestIdx < 0) break

            val a = work[bestIdx]
            val b = work[bestIdx + 1]
            val wA = a.second.diff.coerceAtLeast(1f)
            val wB = b.second.diff.coerceAtLeast(1f)
            val wSum = wA + wB
            val mergedU = (a.first * wA + b.first * wB) / wSum
            val mergedPeak = Peak(
                x = (a.second.x * wA + b.second.x * wB) / wSum,
                y = (a.second.y * wA + b.second.y * wB) / wSum,
                diff = max(a.second.diff, b.second.diff),
            )
            work[bestIdx] = mergedU to mergedPeak
            work.removeAt(bestIdx + 1)
            mergedCount[bestIdx] = mergedCount[bestIdx] + mergedCount[bestIdx + 1]
            mergedCount.removeAt(bestIdx + 1)
        }

        return if (work.size < sorted.size && work.size >= targetSlotCount) {
            CoalescedChain(work, mergedCount)
        } else {
            null
        }
    }

    fun scoreNPointWindow(
        window: List<Pair<Float, Peak>>,
        slotCount: Int,
        minLenGrid: Float,
        maxRmsRatio: Float = 0.16f,
    ): Float? {
        val lastSlot = slotCount - 1
        val pitchSpans = lastSlot.toFloat()
        val u0 = window[0].first
        val uLast = window[lastSlot].first
        val span = uLast - u0
        if (span < minLenGrid) return null

        // Check monotonic spacing regularity (allows perspective foreshortening up to 2:1)
        val avgPitch = span / pitchSpans
        var prevGap = -1f
        for (m in 0 until lastSlot) {
            val gap = window[m + 1].first - window[m].first
            if (gap < avgPitch * 0.42f || gap > avgPitch * 1.75f) {
                return null
            }
            if (prevGap > 0f) {
                val ratio = gap / prevGap
                if (ratio < 0.58f || ratio > 1.72f) {
                    return null
                }
            }
            prevGap = gap
        }

        // Reject chains with wildly uneven blob brightness (characteristic of random reflections).
        var minDiff = Float.MAX_VALUE
        var maxDiff = 0f
        var meanDiff = 0f
        for (m in 0 until slotCount) {
            val d = window[m].second.diff
            if (d < minDiff) minDiff = d
            if (d > maxDiff) maxDiff = d
            meanDiff += d
        }
        if (maxDiff <= 0f || minDiff < maxDiff * MIN_UNIFORMITY_RATIO) return null
        meanDiff /= slotCount

        if (slotCount == 2) {
            return meanDiff
        }

        // Fit 1D projective model u(s) = (p0 + p1*s) / (1 + c*s)
        val uVals = FloatArray(slotCount) { window[it].first - u0 }
        val fit = fit1DProjective(uVals) ?: return null
        val rmsRatio = fit.rmsError / avgPitch
        if (rmsRatio > maxRmsRatio) return null

        return meanDiff / (1f + 5f * rmsRatio)
    }

    /**
     * Builds a locked multi-lane [StripModel] directly from CRC-validated discovery modulation
     * peaks (`lastHighDiffGrid`), refining against [frame] when the LEDs happen to be visible
     * right now but still locking immediately even if [frame] is already dim/dark at the start
     * of the 50 ms LOW handover!
     */
    fun buildModelFromDiscoveryCoords(
        frame: LuminanceFrame,
        coarseX: FloatArray,
        coarseY: FloatArray,
        grid: ModulationGridTracker,
    ): StripModel? {
        val slotCount = coarseX.size
        if (slotCount < 2 || slotCount > MAX_SLOT_COUNT) return null
        val lastSlot = slotCount - 1
        val pitchSpans = lastSlot.toFloat()

        var dx0 = coarseX[lastSlot] - coarseX[0]
        var dy0 = coarseY[lastSlot] - coarseY[0]
        val len0 = hypot(dx0.toDouble(), dy0.toDouble()).toFloat()
        val minSpanPx = if (slotCount == 2) 8f else 14f
        if (len0 < minSpanPx) return null

        val shouldFlip = if (abs(dx0) >= abs(dy0)) dx0 < 0f else dy0 < 0f
        if (shouldFlip) {
            for (i in 0 until slotCount / 2) {
                val tx = coarseX[i]
                val ty = coarseY[i]
                coarseX[i] = coarseX[lastSlot - i]
                coarseY[i] = coarseY[lastSlot - i]
                coarseX[lastSlot - i] = tx
                coarseY[lastSlot - i] = ty
            }
            dx0 = -dx0
            dy0 = -dy0
        }

        val initDirX = dx0 / len0
        val initDirY = dy0 / len0
        val initPerpX = -initDirY
        val initPerpY = initDirX
        val initPitch = len0 / pitchSpans
        val searchRadius = (initPitch * 0.36f).coerceIn(3f, 44f)

        val refX = FloatArray(slotCount)
        val refY = FloatArray(slotCount)
        val slotBgs = FloatArray(slotCount)
        var peakSum = 0f

        for (i in 0 until slotCount) {
            val perpBg = grid.sampleModMinPerp(coarseX[i], coarseY[i], initPerpX, initPerpY, initPitch)
            slotBgs[i] = perpBg
            val measured = measureLocalCentroid(
                frame = frame,
                predX = coarseX[i],
                predY = coarseY[i],
                searchRadiusPx = searchRadius,
                localBg = perpBg,
                axisDirX = initDirX,
                axisDirY = initDirY,
                minModSpan = MIN_MOD_SPAN * 0.45f,
                grid = grid,
            )
            if (measured.contrast >= MIN_PEDESTAL_SLOT_CONTRAST) {
                refX[i] = measured.cx
                refY[i] = measured.cy
            } else {
                refX[i] = coarseX[i]
                refY[i] = coarseY[i]
            }
            peakSum += max(grid.sampleHighDiffAt(refX[i], refY[i]), measured.contrast)
        }

        var meanX = 0f
        var meanY = 0f
        for (i in 0 until slotCount) {
            meanX += refX[i]
            meanY += refY[i]
        }
        meanX /= slotCount
        meanY /= slotCount

        var sxx = 0f
        var syy = 0f
        var sxy = 0f
        for (i in 0 until slotCount) {
            val rx = refX[i] - meanX
            val ry = refY[i] - meanY
            sxx += rx * rx
            syy += ry * ry
            sxy += rx * ry
        }
        val lineAngle = 0.5f * atan2(2f * sxy, sxx - syy)
        var dirX = cos(lineAngle)
        var dirY = sin(lineAngle)
        if (dirX * initDirX + dirY * initDirY < 0f) {
            dirX = -dirX
            dirY = -dirY
        }

        val uVals = FloatArray(slotCount)
        for (i in 0 until slotCount) {
            uVals[i] = (refX[i] - meanX) * dirX + (refY[i] - meanY) * dirY
        }
        val totalSpan = uVals[lastSlot] - uVals[0]
        if (totalSpan < minSpanPx) return null
        val avgGap = totalSpan / pitchSpans
        for (i in 0 until lastSlot) {
            val gap = uVals[i + 1] - uVals[i]
            if (gap < avgGap * 0.45f || gap > avgGap * 1.80f) {
                return null
            }
        }

        val fit = fit1DProjective(uVals)
        val p0 = fit?.p0 ?: 0f
        val halfLen = (fit?.p1 ?: (len0 * 0.5f)).coerceAtLeast(4f)
        val perspC = if (slotCount <= 2) 0f else (fit?.c ?: 0f).coerceIn(-MAX_PERSPECTIVE_C, MAX_PERSPECTIVE_C)
        val meanPeak = (peakSum / slotCount).coerceAtLeast(MIN_LOCK_SLOT_CONTRAST)

        val model = StripModel(
            slotCount = slotCount,
            centerX = meanX + dirX * p0,
            centerY = meanY + dirY * p0,
            dirX = dirX,
            dirY = dirY,
            halfLengthPx = halfLen,
            anchorHalfLengthPx = halfLen,
            perspectiveC = perspC,
            pitchPx = (halfLen * 2f) / pitchSpans,
            peakContrast = meanPeak,
            lastLitTimestampNs = frame.timestampNs,
            hasPedestal = false,
            pedestalContrast = 0f,
        )
        model.recomputeSlotCoords()

        var pedCount = 0
        var pedSum = 0f
        for (i in 0 until slotCount) {
            model.slotLit[i] = true
            model.slotPcbBg[i] = slotBgs[i]
            val slotMin = grid.sampleModMinAt(model.slotX[i], model.slotY[i])
            val pedExcess = slotMin - slotBgs[i]
            if (pedExcess >= MIN_PEDESTAL_TRACK_CONTRAST) {
                pedCount++
                pedSum += pedExcess
            }
        }
        if (pedCount == slotCount) {
            model.hasPedestal = true
            model.pedestalContrast = pedSum / slotCount
        }
        return model
    }

    /**
     * Refines `N` coarse full-resolution slot coordinates via local perpendicular-background-subtracted
     * centroids, fits the 2D strip axis + 1D projective spacing model, and verifies high, uniform
     * SNR across all `N` slots before locking.
     */
    fun refineAndBuildModel(
        frame: LuminanceFrame,
        coarseX: FloatArray,
        coarseY: FloatArray,
        grid: ModulationGridTracker,
    ): StripModel? {
        val slotCount = coarseX.size
        if (slotCount < 2 || slotCount > MAX_SLOT_COUNT) return null
        val lastSlot = slotCount - 1
        val pitchSpans = lastSlot.toFloat()

        // Canonicalize orientation so slot 0 -> slot (N-1) always goes left-to-right (or top-to-bottom).
        var dx0 = coarseX[lastSlot] - coarseX[0]
        var dy0 = coarseY[lastSlot] - coarseY[0]
        val len0 = hypot(dx0.toDouble(), dy0.toDouble()).toFloat()
        val minSpanPx = if (slotCount == 2) 8f else 14f
        if (len0 < minSpanPx) return null

        val shouldFlip = if (abs(dx0) >= abs(dy0)) dx0 < 0f else dy0 < 0f
        if (shouldFlip) {
            for (i in 0 until slotCount / 2) {
                val tx = coarseX[i]
                val ty = coarseY[i]
                coarseX[i] = coarseX[lastSlot - i]
                coarseY[i] = coarseY[lastSlot - i]
                coarseX[lastSlot - i] = tx
                coarseY[lastSlot - i] = ty
            }
            dx0 = -dx0
            dy0 = -dy0
        }

        val initDirX = dx0 / len0
        val initDirY = dy0 / len0
        val initPerpX = -initDirY
        val initPerpY = initDirX
        val initPitch = len0 / pitchSpans
        val searchRadius = (initPitch * 0.38f).coerceIn(3f, 48f)
        val minRequiredSlotContrast = MIN_LOCK_SLOT_CONTRAST
        val refineModGate = if (grid.isModGridFresh(frame.timestampNs)) {
            MIN_MOD_SPAN * 0.45f
        } else {
            0f
        }

        val refX = FloatArray(slotCount)
        val refY = FloatArray(slotCount)
        val slotPerpBgs = FloatArray(slotCount)
        var litCount = 0
        var contrastSum = 0f
        var minSlotContrast = Float.MAX_VALUE
        var maxSlotContrast = 0f

        for (i in 0 until slotCount) {
            val perpBg = samplePerpendicularBackground(
                frame = frame,
                cx = coarseX[i],
                cy = coarseY[i],
                perpX = initPerpX,
                perpY = initPerpY,
                pitchPx = initPitch,
            )
            slotPerpBgs[i] = perpBg
            val pcbBg = grid.samplePreFlashGapBg(coarseX, coarseY, i, slotCount)
            val effectiveBg = max(perpBg, pcbBg)
            val measured = measureLocalCentroid(
                frame = frame,
                predX = coarseX[i],
                predY = coarseY[i],
                searchRadiusPx = searchRadius,
                localBg = effectiveBg,
                axisDirX = initDirX,
                axisDirY = initDirY,
                minModSpan = refineModGate,
                grid = grid,
            )
            if (measured.contrast >= minRequiredSlotContrast) {
                refX[i] = measured.cx
                refY[i] = measured.cy
                litCount++
                contrastSum += measured.contrast
                if (measured.contrast < minSlotContrast) minSlotContrast = measured.contrast
                if (measured.contrast > maxSlotContrast) maxSlotContrast = measured.contrast
            } else {
                refX[i] = coarseX[i]
                refY[i] = coarseY[i]
            }
        }

        // Require ALL N slots to be genuinely lit on acquisition AND have consistent brightness.
        if (litCount < slotCount) return null
        if (maxSlotContrast <= 0f || minSlotContrast < maxSlotContrast * MIN_UNIFORMITY_RATIO) {
            return null
        }

        // Total-least-squares 2D line fit across all N refined slots.
        var meanX = 0f
        var meanY = 0f
        for (i in 0 until slotCount) {
            meanX += refX[i]
            meanY += refY[i]
        }
        meanX /= slotCount
        meanY /= slotCount

        var sxx = 0f
        var syy = 0f
        var sxy = 0f
        for (i in 0 until slotCount) {
            val rx = refX[i] - meanX
            val ry = refY[i] - meanY
            sxx += rx * rx
            syy += ry * ry
            sxy += rx * ry
        }
        val lineAngle = 0.5f * atan2(2f * sxy, sxx - syy)
        var dirX = cos(lineAngle)
        var dirY = sin(lineAngle)
        if (dirX * initDirX + dirY * initDirY < 0f) {
            dirX = -dirX
            dirY = -dirY
        }

        // Project all N refined centers onto the fitted axis and verify N DISTINCT, uniquely
        // spaced peaks (rejects cases where adjacent slots snapped onto the same physical LED!).
        val uVals = FloatArray(slotCount)
        for (i in 0 until slotCount) {
            uVals[i] = (refX[i] - meanX) * dirX + (refY[i] - meanY) * dirY
        }
        val totalSpan = uVals[lastSlot] - uVals[0]
        if (totalSpan < minSpanPx) return null
        val avgGap = totalSpan / pitchSpans
        for (i in 0 until lastSlot) {
            val gap = uVals[i + 1] - uVals[i]
            if (gap < avgGap * 0.52f || gap > avgGap * 1.72f) {
                return null
            }
        }

        val fit = fit1DProjective(uVals)
        val p0 = fit?.p0 ?: 0f
        val halfLen = (fit?.p1 ?: (len0 * 0.5f)).coerceAtLeast(4f)
        val perspC = if (slotCount <= 2) 0f else (fit?.c ?: 0f).coerceIn(-MAX_PERSPECTIVE_C, MAX_PERSPECTIVE_C)
        val meanContrast = (contrastSum / litCount).coerceAtLeast(minRequiredSlotContrast)

        val model = StripModel(
            slotCount = slotCount,
            centerX = meanX + dirX * p0,
            centerY = meanY + dirY * p0,
            dirX = dirX,
            dirY = dirY,
            halfLengthPx = halfLen,
            anchorHalfLengthPx = halfLen,
            perspectiveC = perspC,
            pitchPx = (halfLen * 2f) / pitchSpans,
            peakContrast = meanContrast,
            lastLitTimestampNs = frame.timestampNs,
            hasPedestal = false,
            pedestalContrast = 0f,
        )
        model.recomputeSlotCoords()
        for (i in 0 until slotCount) {
            model.slotLit[i] = true
        }

        var prePedestalCount = 0
        var prePedestalSum = 0f
        for (i in 0 until slotCount) {
            val preSlot = grid.samplePreFlashBg(model.slotX[i], model.slotY[i])
            val preGap = grid.samplePreFlashGapBg(model.slotX, model.slotY, i, slotCount)
            model.slotPcbBg[i] = min(preSlot, preGap)
            val preExcess = preSlot - max(slotPerpBgs[i], model.slotPcbBg[i])
            if (preExcess >= MIN_PEDESTAL_TRACK_CONTRAST) {
                prePedestalCount++
                prePedestalSum += preExcess
            }
        }
        if (prePedestalCount == slotCount) {
            model.hasPedestal = true
            model.pedestalContrast = prePedestalSum / slotCount
        }
        return model
    }

    fun samplePerpendicularBackground(
        frame: LuminanceFrame,
        cx: Float,
        cy: Float,
        perpX: Float,
        perpY: Float,
        pitchPx: Float,
    ): Float {
        val d1 = (pitchPx * 0.95f).coerceAtLeast(3f)
        val d2 = (pitchPx * 1.35f).coerceAtLeast(5f)
        val s0 = frame.sampleUprightPeakChannel((cx + perpX * d1).toInt(), (cy + perpY * d1).toInt())
        val s1 = frame.sampleUprightPeakChannel((cx - perpX * d1).toInt(), (cy - perpY * d1).toInt())
        val s2 = frame.sampleUprightPeakChannel((cx + perpX * d2).toInt(), (cy + perpY * d2).toInt())
        val s3 = frame.sampleUprightPeakChannel((cx - perpX * d2).toInt(), (cy - perpY * d2).toInt())
        var min1 = 255
        var min2 = 255
        val arr = intArrayOf(s0, s1, s2, s3)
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

    /**
     * Computes the intensity-weighted blob center inside [searchRadiusPx] around ([predX], [predY])
     * over all pixels above 58% of peak contrast. Rejects outer-rim pixels along the strip axis
     * whose outward gradient rises toward a bright adjacent HIGH neighbor so a dim LOW pedestal
     * blob is never pulled sideways by a neighboring HIGH halo. When [minModSpan] > 0, ignores
     * non-modulating static bright pixels so nearby room lights/reflections cannot pull the track.
     */
    fun measureLocalCentroid(
        frame: LuminanceFrame,
        predX: Float,
        predY: Float,
        searchRadiusPx: Float,
        localBg: Float,
        axisDirX: Float = 0f,
        axisDirY: Float = 0f,
        minModSpan: Float = 0f,
        grid: ModulationGridTracker? = null,
    ): CentroidMeasurement {
        val rInt = searchRadiusPx.toInt().coerceIn(2, 48)
        val step = when {
            rInt > 28 -> 3
            rInt > 16 -> 2
            else -> 1
        }
        val cxInt = predX.toInt()
        val cyInt = predY.toInt()
        val rSq = rInt * rInt
        val checkBleed = (axisDirX != 0f || axisDirY != 0f) && rInt >= 4
        val rimAlongThr = searchRadiusPx * 0.72f
        val probeStepPx = max(2f, step * 2f)

        var peakY = -1
        var bestPx = cxInt
        var bestPy = cyInt
        var bestDistSq = Int.MAX_VALUE

        for (dy in -rInt..rInt step step) {
            val dySq = dy * dy
            for (dx in -rInt..rInt step step) {
                val dSq = dx * dx + dySq
                if (dSq > rSq) continue
                val px = cxInt + dx
                val py = cyInt + dy
                if (minModSpan > 0f && grid != null && grid.sampleModSpanAt(px.toFloat(), py.toFloat()) < minModSpan) {
                    continue
                }
                val v = frame.sampleUprightPeakChannel(px, py)
                if (checkBleed) {
                    val along = dx * axisDirX + dy * axisDirY
                    if (abs(along) > rimAlongThr) {
                        val sign = if (along >= 0f) 1f else -1f
                        val ox = (px + axisDirX * sign * probeStepPx).toInt()
                        val oy = (py + axisDirY * sign * probeStepPx).toInt()
                        if (frame.sampleUprightPeakChannel(ox, oy) > v + 3) {
                            continue
                        }
                    }
                }
                if (v > peakY || (v == peakY && dSq < bestDistSq)) {
                    peakY = v
                    bestPx = px
                    bestPy = py
                    bestDistSq = dSq
                }
            }
        }

        val contrast = (peakY - localBg).coerceAtLeast(0f)
        if (contrast < 8f) {
            return CentroidMeasurement(predX, predY, contrast)
        }

        val blobFloor = localBg + contrast * 0.58f
        var wSum = 0f
        var xSum = 0f
        var ySum = 0f
        for (dy in -rInt..rInt step step) {
            val dySq = dy * dy
            for (dx in -rInt..rInt step step) {
                val dSq = dx * dx + dySq
                if (dSq > rSq) continue
                val px = cxInt + dx
                val py = cyInt + dy
                if (minModSpan > 0f && grid != null && grid.sampleModSpanAt(px.toFloat(), py.toFloat()) < minModSpan) {
                    continue
                }
                val v = frame.sampleUprightPeakChannel(px, py)
                val wt = (v - blobFloor).coerceAtLeast(0f)
                if (wt > 0f) {
                    if (checkBleed) {
                        val along = dx * axisDirX + dy * axisDirY
                        if (abs(along) > rimAlongThr) {
                            val sign = if (along >= 0f) 1f else -1f
                            val ox = (px + axisDirX * sign * probeStepPx).toInt()
                            val oy = (py + axisDirY * sign * probeStepPx).toInt()
                            if (frame.sampleUprightPeakChannel(ox, oy) > v + 3) {
                                continue
                            }
                        }
                    }
                    wSum += wt
                    xSum += px * wt
                    ySum += py * wt
                }
            }
        }

        return if (wSum > 0f) {
            CentroidMeasurement(xSum / wSum, ySum / wSum, contrast)
        } else {
            CentroidMeasurement(bestPx.toFloat(), bestPy.toFloat(), contrast)
        }
    }

    /**
     * Closed-form 3x3 linear least-squares fit of the 1D perspective model:
     * `u(s) = (p0 + p1 * s) / (1 + c * s)` for `s_i = (2 * i - (N - 1)) / (N - 1)` in `[-1, 1]`.
     * For `N == 2`, returns the exact linear fit (`c = 0`).
     */
    fun fit1DProjective(u: FloatArray): ProjectiveFit1D? {
        val count = u.size
        if (count < 2) return null
        if (count == 2) {
            val p0 = (u[0] + u[1]) * 0.5f
            val p1 = (u[1] - u[0]) * 0.5f
            return ProjectiveFit1D(p0 = p0, p1 = p1, c = 0f, rmsError = 0f)
        }

        val last = count - 1
        val spans = last.toDouble()
        var a00 = 0.0; var a01 = 0.0; var a02 = 0.0; var b0 = 0.0
        var a11 = 0.0; var a12 = 0.0; var b1 = 0.0
        var a22 = 0.0; var b2 = 0.0

        for (i in 0 until count) {
            val s = (2 * i - last) / spans
            val ui = u[i].toDouble()
            val x0 = 1.0
            val x1 = s
            val x2 = -s * ui
            a00 += x0 * x0; a01 += x0 * x1; a02 += x0 * x2; b0 += x0 * ui
            a11 += x1 * x1; a12 += x1 * x2; b1 += x1 * ui
            a22 += x2 * x2; b2 += x2 * ui
        }

        val det = a00 * (a11 * a22 - a12 * a12) -
            a01 * (a01 * a22 - a12 * a02) +
            a02 * (a01 * a12 - a11 * a02)
        if (abs(det) < 1e-9) return null

        val det0 = b0 * (a11 * a22 - a12 * a12) -
            a01 * (b1 * a22 - a12 * b2) +
            a02 * (b1 * a12 - a11 * b2)
        val det1 = a00 * (b1 * a22 - a12 * b2) -
            b0 * (a01 * a22 - a12 * a02) +
            a02 * (a01 * b2 - b1 * a02)
        val det2 = a00 * (a11 * b2 - b1 * a12) -
            a01 * (a01 * b2 - b1 * a02) +
            b0 * (a01 * a12 - a11 * a02)

        val p0 = (det0 / det).toFloat()
        val p1 = (det1 / det).toFloat()
        val c = (det2 / det).toFloat()

        if (!p0.isFinite() || !p1.isFinite() || !c.isFinite() || abs(c) > MAX_PERSPECTIVE_C) {
            return null
        }

        val spansF = last.toFloat()
        var sqErr = 0f
        for (i in 0 until count) {
            val s = (2 * i - last) / spansF
            val pred = (p0 + p1 * s) / (1f + c * s)
            val e = pred - u[i]
            sqErr += e * e
        }
        return ProjectiveFit1D(p0, p1, c, sqrt(sqErr / count))
    }
}
