package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision

import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.AUTO_SEARCH_COUNTS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.COALESCED_AUTO_COUNTS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.DEFAULT_SLOT_COUNT
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MAX_SLOT_COUNT
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_BLOOMED_BAR_DIFF
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_FLASH_DIFF
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_FLICKER_EDGES_TO_LOCK
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_LOCK_SLOT_CONTRAST
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_MANUAL_SINGLE_LANE_FLICKER_EDGES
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
 * Flicker-first strip acquisition engine for [OpticalStripTracker].
 *
 * Acquires initial [StripModel] locks strictly from temporal modulation or confirmed flashes
 * (never static room brightness):
 * - Single-lane localized flickering sources (bulb, flash, monochrome strip)
 * - Exact `N`-peak collinear strips fitted with 1D projective foreshortening
 * - Coalesced multi-LED grouped blobs (`BlobLeds >= 2`, with or without inter-lane gaps)
 * - Elongated bloomed/diffused bar fallback (`GapLeds = 0`)
 */
internal class StripAcquisitionEngine(
    private val grid: ModulationGridTracker,
) {

    fun searchForStrip(
        frame: LuminanceFrame,
        expectedLaneCount: Int?,
        manualSingleLane: Boolean = false,
    ): StripModel? {
        val diffSummary = grid.updateFlashDiff(frame)
            // Never lock on static frame 0; only allow immediate acquisition if a localized
            // flicker was already confirmed in the persistent modulation grid (e.g. after evicting
            // a stale static lock in favor of an actively flickering lamp elsewhere).
            ?: return acquireConfirmedLocalizedFlicker(frame, expectedLaneCount, manualSingleLane)

        // If 1-lane monochrome mode is already expected, acquire directly onto the flickering
        // source as a 1-slot cutout instead of provisionally locking onto a multi-LED subset.
        if (expectedLaneCount == 1) {
            return acquireConfirmedLocalizedFlicker(frame, expectedLaneCount, manualSingleLane)
        }

        val step = grid.gridStep
        val size = grid.gridW * grid.gridH
        val searchCounts = activeSearchCounts(expectedLaneCount)
        val multiLaneTarget = expectedLaneCount?.takeIf { it >= 2 }
        val minBrightPixels = multiLaneTarget ?: DEFAULT_SLOT_COUNT

        // Path 1 (Fast 1-frame temporal-diff flash lock): handles both OFF->HIGH and LOW->HIGH
        // global discovery pulses. Rejects whole-scene shifts (> 34%) and motion wakes while
        // still accepting close-up wide square-tile strips.
        val validFlashFrame = diffSummary.maxDiff >= MIN_FLASH_DIFF &&
            diffSummary.brightPixelCount in minBrightPixels..(size * 0.34f).toInt() &&
            !(diffSummary.negDiffPixelCount >= 8 &&
                diffSummary.negDiffPixelCount > (diffSummary.brightPixelCount * 0.35f).toInt())

        if (validFlashFrame) {
            val compThreshold = max(MIN_FLASH_DIFF, diffSummary.maxDiff * 0.38f)
            val components = grid.extractBrightComponents(
                grid = grid.diffGrid,
                threshold = compThreshold,
                maxBlobCells = max(24, size / 8),
            )

            var candidate = matchFlashCandidates(components, searchCounts, step, frame, expectedLaneCount)

            if (candidate == null) {
                val peakThreshold = max(MIN_FLASH_DIFF, diffSummary.maxDiff * 0.38f)
                val rawPeaks = grid.extractLocalMaximaPeaks(grid.diffGrid, peakThreshold)
                candidate = matchFlashCandidates(rawPeaks, searchCounts, step, frame, expectedLaneCount)
            }

            if (candidate == null) {
                candidate = findBloomedBarStrip(
                    threshold = compThreshold,
                    step = step,
                    frame = frame,
                    slotCount = multiLaneTarget ?: DEFAULT_SLOT_COUNT,
                )
            }

            if (candidate != null) {
                return candidate
            }
        }

        // Path 2 (Confirmed localized flicker lock): acquires any actively flickering lamp/strip
        // (1-LED bulb, 2-LED strip, 15-LED monochrome strip, or multi-LED strip entered mid-HIGH)
        // from the pure temporal modulation map once a genuine in-phase flicker cycle is confirmed.
        // Static high-brightness room lights and reflections produce zero modulation and are ignored.
        return acquireConfirmedLocalizedFlicker(frame, expectedLaneCount, manualSingleLane)
    }

    fun buildSingleLaneModelFromDiscovery(frame: LuminanceFrame): StripModel? {
        if (!grid.hasFreshHighDiff(frame.timestampNs)) return null
        val w = grid.gridW
        val h = grid.gridH
        val size = w * h
        val step = grid.gridStep
        val highDiffGrid = grid.lastHighDiffGrid
        val threshold = max(MIN_MOD_SPAN * 0.85f, grid.lastHighDiffMax * 0.32f)

        var count = 0
        var wSum = 0f
        var meanX = 0f
        var meanY = 0f
        var sumXX = 0f
        var sumYY = 0f
        var sumXY = 0f

        for (i in 0 until size) {
            val wt = highDiffGrid[i]
            if (wt < threshold) continue
            val gx = (i % w).toFloat()
            val gy = (i / w).toFloat()
            count++
            wSum += wt
            meanX += gx * wt
            meanY += gy * wt
            sumXX += gx * gx * wt
            sumYY += gy * gy * wt
            sumXY += gx * gy * wt
        }
        if (count == 0 || wSum <= 0f) return null

        meanX /= wSum
        meanY /= wSum
        val cxx = (sumXX / wSum) - meanX * meanX
        val cyy = (sumYY / wSum) - meanY * meanY
        val cxy = (sumXY / wSum) - meanX * meanY

        val trace = cxx + cyy
        val det = (cxx - cyy) * (cxx - cyy) + 4f * cxy * cxy
        val root = sqrt(det.coerceAtLeast(0f))
        val lambda1 = (trace + root) * 0.5f
        val lambda2 = ((trace - root) * 0.5f).coerceAtLeast(0.05f)
        val elongated = (lambda1 / lambda2) >= 1.8f

        var dirX = 1f
        var dirY = 0f
        if (elongated) {
            val angle = 0.5f * atan2(2f * cxy, cxx - cyy)
            dirX = cos(angle)
            dirY = sin(angle)
            val flip = if (abs(dirX) >= abs(dirY)) dirX < 0f else dirY < 0f
            if (flip) {
                dirX = -dirX
                dirY = -dirY
            }
        }

        var uMin = Float.MAX_VALUE
        var uMax = -Float.MAX_VALUE
        var vMin = Float.MAX_VALUE
        var vMax = -Float.MAX_VALUE
        var nearestActiveGx = meanX
        var nearestActiveGy = meanY
        var nearestDistSq = Float.MAX_VALUE

        for (i in 0 until size) {
            val wt = highDiffGrid[i]
            if (wt < threshold) continue
            val gx = (i % w).toFloat()
            val gy = (i / w).toFloat()
            val rx = gx - meanX
            val ry = gy - meanY
            val u = rx * dirX + ry * dirY
            val v = -rx * dirY + ry * dirX
            if (u < uMin) uMin = u
            if (u > uMax) uMax = u
            if (v < vMin) vMin = v
            if (v > vMax) vMax = v

            val dSq = rx * rx + ry * ry
            if (dSq < nearestDistSq) {
                nearestDistSq = dSq
                nearestActiveGx = gx
                nearestActiveGy = gy
            }
        }

        var anchorX = meanX * step
        var anchorY = meanY * step
        // On even-LED strips where the geometric midpoint sits in an inter-LED gap, snap the
        // 1-lane sampling anchor onto the nearest physical LED so sampling stays dead-center.
        if (grid.sampleHighDiffAt(anchorX, anchorY) < threshold * 0.75f) {
            anchorX = nearestActiveGx * step
            anchorY = nearestActiveGy * step
        }

        val halfPerpPx = ((vMax - vMin) * 0.5f * step + step * 1.5f).coerceAtLeast(10f)
        val maxPitchPx = min(frame.uprightWidth, frame.uprightHeight) * 0.42f
        val pitchPx = (halfPerpPx * 1.15f).coerceIn(12f, max(44f, maxPitchPx))
        val perpX = -dirY
        val perpY = dirX

        val perpBg = grid.sampleModMinPerp(anchorX, anchorY, perpX, perpY, pitchPx)
        val measured = StripGeometryFitter.measureLocalCentroid(
            frame = frame,
            predX = anchorX,
            predY = anchorY,
            searchRadiusPx = max(pitchPx * 0.55f, 12f).coerceIn(8f, 36f),
            localBg = perpBg,
            minModSpan = MIN_MOD_SPAN * 0.45f,
            grid = grid,
        )
        if (measured.contrast >= MIN_PEDESTAL_SLOT_CONTRAST) {
            anchorX = measured.cx
            anchorY = measured.cy
        }

        val anchorOffsetAlong = abs((anchorX - meanX * step) * dirX + (anchorY - meanY * step) * dirY)
        val halfLenPx = max(8f, (uMax - uMin) * 0.5f * step + step * 1.5f + anchorOffsetAlong)
        val centerMin = grid.sampleModMinAt(anchorX, anchorY)
        val preExcess = (centerMin - perpBg).coerceAtLeast(0f)
        val hasPedestal = preExcess >= MIN_PEDESTAL_TRACK_CONTRAST

        val model = StripModel(
            slotCount = 1,
            centerX = anchorX,
            centerY = anchorY,
            dirX = dirX,
            dirY = dirY,
            halfLengthPx = halfLenPx,
            anchorHalfLengthPx = halfLenPx,
            perspectiveC = 0f,
            pitchPx = pitchPx,
            peakContrast = max(MIN_LOCK_SLOT_CONTRAST, grid.lastHighDiffMax),
            lastLitTimestampNs = frame.timestampNs,
            hasPedestal = hasPedestal,
            pedestalContrast = if (hasPedestal) preExcess else 0f,
        )
        model.slotPcbBg[0] = perpBg
        model.recomputeSlotCoords()
        model.slotLit[0] = true
        return model
    }

    fun buildMultiLaneModelFromDiscovery(
        laneCount: Int,
        frame: LuminanceFrame,
    ): StripModel? {
        if (!grid.hasFreshHighDiff(frame.timestampNs) || laneCount < 2) return null
        val step = grid.gridStep
        val size = grid.gridW * grid.gridH
        val threshold = max(MIN_MOD_SPAN, grid.lastHighDiffMax * 0.35f)

        val components = grid.extractBrightComponents(
            grid = grid.lastHighDiffGrid,
            threshold = threshold,
            maxBlobCells = max(24, size / 8),
        )
        matchDiscoveryMultiLanePeaks(components, laneCount, step, frame)?.let { return it }

        val rawPeaks = grid.extractLocalMaximaPeaks(grid.lastHighDiffGrid, threshold)
        matchDiscoveryMultiLanePeaks(rawPeaks, laneCount, step, frame)?.let { return it }

        return findBloomedBarStrip(
            threshold = threshold,
            step = step,
            frame = frame,
            slotCount = laneCount,
            gridBuffer = grid.lastHighDiffGrid,
            fromDiscovery = true,
        )
    }

    private fun buildAutoMultiLaneModelFromDiscovery(
        frame: LuminanceFrame,
        expectedLaneCount: Int?,
    ): StripModel? {
        if (!grid.hasFreshHighDiff(frame.timestampNs)) return null
        val step = grid.gridStep
        val size = grid.gridW * grid.gridH
        val threshold = max(MIN_MOD_SPAN, grid.lastHighDiffMax * 0.35f)
        val searchCounts = activeSearchCounts(expectedLaneCount)

        val components = grid.extractBrightComponents(
            grid = grid.lastHighDiffGrid,
            threshold = threshold,
            maxBlobCells = max(24, size / 8),
        )
        findStripAcrossCounts(components, searchCounts, step, frame, fromDiscovery = true)?.let { return it }
        for (target in COALESCED_AUTO_COUNTS) {
            if (components.size > target) {
                findCoalescedNBlobStrip(components, target, step, frame, fromDiscovery = true)?.let { return it }
            }
        }

        val rawPeaks = grid.extractLocalMaximaPeaks(grid.lastHighDiffGrid, threshold)
        findStripAcrossCounts(rawPeaks, searchCounts, step, frame, fromDiscovery = true)?.let { return it }
        for (target in COALESCED_AUTO_COUNTS) {
            if (rawPeaks.size > target) {
                findCoalescedNBlobStrip(rawPeaks, target, step, frame, fromDiscovery = true)?.let { return it }
            }
        }
        return null
    }

    private fun acquireConfirmedLocalizedFlicker(
        frame: LuminanceFrame,
        expectedLaneCount: Int?,
        manualSingleLane: Boolean = false,
    ): StripModel? {
        val minEdges = if (manualSingleLane) {
            MIN_MANUAL_SINGLE_LANE_FLICKER_EDGES
        } else {
            MIN_FLICKER_EDGES_TO_LOCK
        }
        if (grid.localizedFlickerEdges < minEdges || !grid.hasFreshHighDiff(frame.timestampNs)) {
            return null
        }
        val explicitMulti = expectedLaneCount?.takeIf { it >= 2 }
        if (explicitMulti != null) {
            return buildMultiLaneModelFromDiscovery(explicitMulti, frame)
        }
        if (expectedLaneCount == 1) {
            return buildSingleLaneModelFromDiscovery(frame)
        }
        return buildAutoMultiLaneModelFromDiscovery(frame, expectedLaneCount)
            ?: buildSingleLaneModelFromDiscovery(frame)
    }

    private fun activeSearchCounts(expectedLaneCount: Int?): IntArray =
        if (expectedLaneCount != null && expectedLaneCount >= 2) intArrayOf(expectedLaneCount) else AUTO_SEARCH_COUNTS

    private fun matchDiscoveryMultiLanePeaks(
        peaks: List<Peak>,
        laneCount: Int,
        step: Int,
        frame: LuminanceFrame,
    ): StripModel? {
        if (peaks.size < laneCount) return null

        // 1. Prefer coalesced multi-LED groups (e.g. [L0, L0, _, L1, L1] -> 2 lanes).
        if (peaks.size > laneCount) {
            findCoalescedNBlobStrip(
                peaks = peaks,
                targetSlotCount = laneCount,
                step = step,
                frame = frame,
                fromDiscovery = true,
            )?.let { return it }
        }

        // 2. Exact integer multiples k * N for GapLeds=0 grouped lanes (e.g. 8 LEDs = 4x2 lanes,
        //    checked before bare N peaks so we never lock onto only half of a multi-LED strip).
        for (k in 4 downTo 2) {
            val totalSlots = laneCount * k
            if (totalSlots > MAX_SLOT_COUNT || peaks.size < totalSlots) continue
            findNPeakStrip(
                peaks = peaks,
                slotCount = totalSlots,
                step = step,
                frame = frame,
                fromDiscovery = true,
            )?.let { return it }
        }

        // 3. Exact N peaks (e.g. 2 LEDs, 4 LEDs, 8 LEDs).
        return findNPeakStrip(
            peaks = peaks,
            slotCount = laneCount,
            step = step,
            frame = frame,
            fromDiscovery = true,
        )
    }

    /**
     * Matches flashing candidate peaks/components against the active lane counts, supporting both
     * 1-LED-per-lane strips and multi-LED grouped lanes (`BlobLeds >= 2`, with or without gaps).
     */
    private fun matchFlashCandidates(
        peaks: List<Peak>,
        searchCounts: IntArray,
        step: Int,
        frame: LuminanceFrame,
        expectedLaneCount: Int?,
    ): StripModel? {
        val explicitTarget = expectedLaneCount?.takeIf { it >= 2 }
        if (explicitTarget != null) {
            // 1. Prefer coalescing multi-LED groups (e.g. 4 LEDs as 2 pairs -> 2 lanes) BEFORE
            //    raw peak matching so we never lock onto LEDs belonging to a subset of lanes.
            if (peaks.size > explicitTarget) {
                val coalesced = findCoalescedNBlobStrip(
                    peaks = peaks,
                    targetSlotCount = explicitTarget,
                    step = step,
                    frame = frame,
                )
                if (coalesced != null) return coalesced
            }
            // 2. Support evenly spaced GapLeds=0 grouped lanes (k * N LEDs, e.g. 8 or 16 LEDs for
            //    a 4-lane strip) before falling back to bare N peaks.
            for (k in 4 downTo 2) {
                val totalSlots = explicitTarget * k
                if (totalSlots > MAX_SLOT_COUNT || peaks.size < totalSlots) continue
                findNPeakStrip(peaks, totalSlots, step, frame)?.let { return it }
            }
            return findNPeakStrip(peaks, explicitTarget, step, frame)
        }

        // Auto-search (pre-discovery):
        // 1. Exact evenly spaced strips of 64, 32, 16, 8, or 4 LEDs.
        findStripAcrossCounts(peaks, searchCounts, step, frame)?.let { return it }

        // 2. Coalesced multi-LED blobs with inter-lane gaps (e.g. [L0, L0, _, L1, L1] -> 2 lanes,
        //    or 4 pairs of 2 LEDs with 1-LED gaps -> 4 lanes).
        //    Note: bare 2-peak flashes are intentionally NOT auto-locked pre-discovery so partial
        //    4-LED frames (e.g. [1,0,1,0]) cannot false-lock; once Discovery v5 validates 2 lanes,
        //    the explicitTarget path above locks onto 2 peaks immediately.
        for (target in COALESCED_AUTO_COUNTS) {
            if (peaks.size > target) {
                findCoalescedNBlobStrip(peaks, target, step, frame)?.let { return it }
            }
        }
        return null
    }

    private fun findStripAcrossCounts(
        peaks: List<Peak>,
        counts: IntArray,
        step: Int,
        frame: LuminanceFrame,
        fromDiscovery: Boolean = false,
    ): StripModel? {
        for (slotCount in counts) {
            if (peaks.size < slotCount) continue
            val candidate = findNPeakStrip(peaks, slotCount, step, frame, fromDiscovery = fromDiscovery)
            if (candidate != null) return candidate
        }
        return null
    }

    private fun findNPeakStrip(
        peaks: List<Peak>,
        slotCount: Int,
        step: Int,
        frame: LuminanceFrame,
        fromDiscovery: Boolean = false,
    ): StripModel? {
        if (peaks.size < slotCount) return null

        val minLenGrid = if (slotCount == 2) {
            max(4f, min(grid.gridW, grid.gridH) * 0.04f)
        } else {
            max(8f, min(grid.gridW, grid.gridH) * 0.08f)
        }
        var bestScore = -1f
        var bestChain: List<Peak>? = null

        val n = min(peaks.size, max(24, slotCount + 16))
        val onLine = ArrayList<Pair<Float, Peak>>(max(16, slotCount + 4))

        for (i in 0 until n) {
            val pA = peaks[i]
            for (j in i + 1 until n) {
                val pB = peaks[j]
                val vx = pB.x - pA.x
                val vy = pB.y - pA.y
                val len = hypot(vx.toDouble(), vy.toDouble()).toFloat()
                if (len < minLenGrid) continue

                if (slotCount == 2) {
                    // Do not lock onto a raw 2-LED pair when additional equally bright peaks lie
                    // collinearly between pA and pB (those belong to a >=3-LED strip).
                    val dx2 = vx / len
                    val dy2 = vy / len
                    val maxPerp2 = max(1.6f, len * 0.065f)
                    val minMidDiff = min(pA.diff, pB.diff) * MIN_UNIFORMITY_RATIO
                    var hasInteriorPeer = false
                    for (k in 0 until n) {
                        if (k == i || k == j) continue
                        val pk = peaks[k]
                        if (pk.diff < minMidDiff) continue
                        val rx = pk.x - pA.x
                        val ry = pk.y - pA.y
                        val proj = rx * dx2 + ry * dy2
                        if (proj > len * 0.12f && proj < len * 0.88f) {
                            val perp = abs(-rx * dy2 + ry * dx2)
                            if (perp <= maxPerp2) {
                                hasInteriorPeer = true
                                break
                            }
                        }
                    }
                    if (hasInteriorPeer) continue

                    val window = listOf(0f to pA, len to pB)
                    val score = StripGeometryFitter.scoreNPointWindow(window, slotCount, minLenGrid) ?: continue
                    if (score > bestScore) {
                        bestScore = score
                        bestChain = listOf(pA, pB)
                    }
                    continue
                }

                val dx = vx / len
                val dy = vy / len
                val maxPerp = max(1.6f, len * 0.065f)

                onLine.clear()
                for (k in 0 until n) {
                    val pk = peaks[k]
                    val rx = pk.x - pA.x
                    val ry = pk.y - pA.y
                    val proj = rx * dx + ry * dy
                    if (proj < -len * 0.04f || proj > len * 1.04f) continue
                    val perp = abs(-rx * dy + ry * dx)
                    if (perp <= maxPerp) {
                        onLine.add(proj to pk)
                    }
                }

                if (onLine.size < slotCount) continue
                onLine.sortBy { it.first }

                // Check contiguous N-peak windows along the line.
                for (start in 0..(onLine.size - slotCount)) {
                    val window = onLine.subList(start, start + slotCount)
                    val score = StripGeometryFitter.scoreNPointWindow(window, slotCount, minLenGrid) ?: continue
                    if (score > bestScore) {
                        bestScore = score
                        bestChain = window.map { it.second }
                    }
                }
            }
        }

        val chain = bestChain ?: return null
        val coarseX = FloatArray(slotCount) { chain[it].x * step }
        val coarseY = FloatArray(slotCount) { chain[it].y * step }
        return if (fromDiscovery) {
            StripGeometryFitter.buildModelFromDiscoveryCoords(frame, coarseX, coarseY, grid)
        } else {
            StripGeometryFitter.refineAndBuildModel(frame, coarseX, coarseY, grid)
        }
    }

    /**
     * Handles multi-LED blobs (e.g. `BlobLeds = 2, GapLeds = 1` for 2, 4, 8, or 16 lanes) where
     * bare or partially diffused LED groups split into `> targetSlotCount` collinear peaks along
     * the strip (`intra-group gap < inter-group gap`). Uses a perspective-invariant local gap
     * ratio (`gap / adjacentGap < 0.72`) to coalesce close intra-group peaks into [targetSlotCount]
     * exact blob midpoints, then validates the 1D strip geometry.
     *
     * For `targetSlotCount == 2`, requires BOTH coalesced groups to come from multi-LED clusters
     * (`mergedCount >= 2`, balanced sizes) so two unrelated room highlights can never false-lock.
     */
    private fun findCoalescedNBlobStrip(
        peaks: List<Peak>,
        targetSlotCount: Int,
        step: Int,
        frame: LuminanceFrame,
        fromDiscovery: Boolean = false,
    ): StripModel? {
        if (peaks.size <= targetSlotCount || targetSlotCount < 2) return null

        val minLenGrid = if (targetSlotCount == 2) {
            max(8f, min(grid.gridW, grid.gridH) * 0.07f)
        } else {
            max(10f, min(grid.gridW, grid.gridH) * 0.10f)
        }
        var bestScore = -1f
        var bestChain: List<Peak>? = null

        val n = min(peaks.size, max(26, targetSlotCount * 3 + 10))
        val onLine = ArrayList<Pair<Float, Peak>>(max(16, targetSlotCount * 4 + 2))
        val maxCollinearPeaks = targetSlotCount * 4 + 2

        for (i in 0 until n) {
            val pA = peaks[i]
            for (j in i + 1 until n) {
                val pB = peaks[j]
                val vx = pB.x - pA.x
                val vy = pB.y - pA.y
                val len = hypot(vx.toDouble(), vy.toDouble()).toFloat()
                if (len < minLenGrid) continue

                val dx = vx / len
                val dy = vy / len
                val maxPerp = max(1.8f, len * 0.068f)

                onLine.clear()
                for (k in 0 until n) {
                    val pk = peaks[k]
                    val rx = pk.x - pA.x
                    val ry = pk.y - pA.y
                    val proj = rx * dx + ry * dy
                    if (proj < -len * 0.04f || proj > len * 1.04f) continue
                    val perp = abs(-rx * dy + ry * dx)
                    if (perp <= maxPerp) {
                        onLine.add(proj to pk)
                    }
                }

                if (onLine.size !in (targetSlotCount + 1)..maxCollinearPeaks) continue
                onLine.sortBy { it.first }

                val coalesced = StripGeometryFitter.coalesceClosePairs(onLine, targetSlotCount) ?: continue
                if (coalesced.peaks.size < targetSlotCount) continue

                for (start in 0..(coalesced.peaks.size - targetSlotCount)) {
                    val window = coalesced.peaks.subList(start, start + targetSlotCount)
                    var hasMergedGroup = false
                    for (m in 0 until targetSlotCount) {
                        if (coalesced.counts[start + m] >= 2) {
                            hasMergedGroup = true
                            break
                        }
                    }
                    if (!hasMergedGroup) continue
                    if (targetSlotCount == 2) {
                        val c0 = coalesced.counts[start]
                        val c1 = coalesced.counts[start + 1]
                        if (c0 < 2 || c1 < 2 || abs(c0 - c1) > 1) continue
                    }
                    val score = StripGeometryFitter.scoreNPointWindow(
                        window = window,
                        slotCount = targetSlotCount,
                        minLenGrid = minLenGrid * 0.65f,
                        maxRmsRatio = 0.14f,
                    ) ?: continue
                    val weightedScore = if (targetSlotCount == 2) {
                        // Prefer wider full-strip symmetric pairs over smaller sub-pairs.
                        score * (1f + 0.02f * (window[1].first - window[0].first))
                    } else {
                        score
                    }
                    if (weightedScore > bestScore) {
                        bestScore = weightedScore
                        bestChain = window.map { it.second }
                    }
                }
            }
        }

        val chain = bestChain ?: return null
        val coarseX = FloatArray(targetSlotCount) { chain[it].x * step }
        val coarseY = FloatArray(targetSlotCount) { chain[it].y * step }
        return if (fromDiscovery) {
            StripGeometryFitter.buildModelFromDiscoveryCoords(frame, coarseX, coarseY, grid)
        } else {
            StripGeometryFitter.refineAndBuildModel(frame, coarseX, coarseY, grid)
        }
    }

    private fun findBloomedBarStrip(
        threshold: Float,
        step: Int,
        frame: LuminanceFrame,
        slotCount: Int = DEFAULT_SLOT_COUNT,
        gridBuffer: FloatArray = grid.diffGrid,
        fromDiscovery: Boolean = false,
    ): StripModel? {
        val w = grid.gridW
        val h = grid.gridH
        val size = w * h
        val visited = grid.visitedGrid
        val bfsQueue = grid.bfsQueue
        visited.fill(false)

        val pitchSpans = (slotCount - 1).toFloat()
        val minLenGrid = max(if (slotCount == 2) 7f else 10f, min(w, h) * if (slotCount == 2) 0.06f else 0.10f)
        val maxBarFrac = if (fromDiscovery || slotCount == 2) 0.34f else 0.26f
        val maxBarCells = max(40, (size * maxBarFrac).toInt())
        val minAspectSq = if (slotCount == 2) 2.0f else 3.2f
        val maxWidthToLen = if (slotCount == 2) 0.68f else 0.50f
        var bestScore = 0f
        var bestBarX0 = 0f
        var bestBarY0 = 0f
        var bestBarX1 = 0f
        var bestBarY1 = 0f

        for (startIdx in 0 until size) {
            if (visited[startIdx] || gridBuffer[startIdx] < threshold) continue

            // BFS connected component
            var head = 0
            var tail = 0
            bfsQueue[tail++] = startIdx
            visited[startIdx] = true

            var count = 0
            var wSum = 0f
            var meanX = 0f
            var meanY = 0f
            var sumXX = 0f
            var sumYY = 0f
            var sumXY = 0f

            while (head < tail) {
                val cur = bfsQueue[head++]
                val cx = cur % w
                val cy = cur / w
                val wt = gridBuffer[cur]
                count++
                wSum += wt
                meanX += cx * wt
                meanY += cy * wt
                sumXX += cx * cx * wt
                sumYY += cy * cy * wt
                sumXY += cx * cy * wt

                if (cx > 0 && !visited[cur - 1] && gridBuffer[cur - 1] >= threshold) {
                    visited[cur - 1] = true
                    bfsQueue[tail++] = cur - 1
                }
                if (cx + 1 < w && !visited[cur + 1] && gridBuffer[cur + 1] >= threshold) {
                    visited[cur + 1] = true
                    bfsQueue[tail++] = cur + 1
                }
                if (cy > 0 && !visited[cur - w] && gridBuffer[cur - w] >= threshold) {
                    visited[cur - w] = true
                    bfsQueue[tail++] = cur - w
                }
                if (cy + 1 < h && !visited[cur + w] && gridBuffer[cur + w] >= threshold) {
                    visited[cur + w] = true
                    bfsQueue[tail++] = cur + w
                }
            }

            if (count < 12 || count > maxBarCells || wSum <= 0f) continue
            val meanBarDiff = wSum / count
            val minBarDiff = if (fromDiscovery) MIN_MOD_SPAN else MIN_BLOOMED_BAR_DIFF
            if (meanBarDiff < minBarDiff) continue

            meanX /= wSum
            meanY /= wSum
            val cxx = (sumXX / wSum) - meanX * meanX
            val cyy = (sumYY / wSum) - meanY * meanY
            val cxy = (sumXY / wSum) - meanX * meanY

            val trace = cxx + cyy
            val det = (cxx - cyy) * (cxx - cyy) + 4f * cxy * cxy
            val root = sqrt(det.coerceAtLeast(0f))
            val lambda1 = (trace + root) * 0.5f
            val lambda2 = ((trace - root) * 0.5f).coerceAtLeast(0.05f)
            val aspectSq = lambda1 / lambda2
            if (aspectSq < minAspectSq) continue

            val angle = 0.5f * atan2(2f * cxy, cxx - cyy)
            val dx = cos(angle)
            val dy = sin(angle)

            var uMin = Float.MAX_VALUE
            var uMax = -Float.MAX_VALUE
            var vMin = Float.MAX_VALUE
            var vMax = -Float.MAX_VALUE
            for (k in 0 until tail) {
                val cur = bfsQueue[k]
                val rx = (cur % w) - meanX
                val ry = (cur / w) - meanY
                val u = rx * dx + ry * dy
                val v = -rx * dy + ry * dx
                if (u < uMin) uMin = u
                if (u > uMax) uMax = u
                if (v < vMin) vMin = v
                if (v > vMax) vMax = v
            }

            val barLen = uMax - uMin
            val barWidth = vMax - vMin
            if (barLen < minLenGrid || barWidth > barLen * maxWidthToLen) continue

            val inset = barLen / (slotCount * 2f)
            val uStart = uMin + inset
            val uEnd = uMax - inset
            val minSlotDiff = max(if (fromDiscovery) MIN_MOD_SPAN else MIN_FLASH_DIFF, threshold * 0.45f)
            var litBarSlots = 0
            for (slot in 0 until slotCount) {
                val uSlot = uStart + (uEnd - uStart) * (slot / pitchSpans)
                val gx = (meanX + dx * uSlot).toInt().coerceIn(0, w - 1)
                val gy = (meanY + dy * uSlot).toInt().coerceIn(0, h - 1)
                if (gridBuffer[gy * w + gx] >= minSlotDiff) {
                    litBarSlots++
                }
            }
            if (litBarSlots < slotCount) continue

            val score = meanBarDiff * barLen
            if (score > bestScore) {
                bestScore = score
                bestBarX0 = (meanX + dx * uStart) * step
                bestBarY0 = (meanY + dy * uStart) * step
                bestBarX1 = (meanX + dx * uEnd) * step
                bestBarY1 = (meanY + dy * uEnd) * step
            }
        }

        if (bestScore <= 0f) return null
        val coarseX = FloatArray(slotCount) { i ->
            val t = i / pitchSpans
            bestBarX0 + (bestBarX1 - bestBarX0) * t
        }
        val coarseY = FloatArray(slotCount) { i ->
            val t = i / pitchSpans
            bestBarY0 + (bestBarY1 - bestBarY0) * t
        }
        val model = if (fromDiscovery) {
            StripGeometryFitter.buildModelFromDiscoveryCoords(frame, coarseX, coarseY, grid)
        } else {
            StripGeometryFitter.refineAndBuildModel(frame, coarseX, coarseY, grid)
        }
        return model?.apply {
            isDiffusedBar = true
            interSlotValleyRatio = max(interSlotValleyRatio, grid.measureGridInterSlotValleyRatio(this, gridBuffer))
        }
    }
}
