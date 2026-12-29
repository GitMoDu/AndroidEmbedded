package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision

import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.BLACK_OFF_PEDESTAL_SUPPRESS_NS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.DIFFUSED_BAR_VALLEY_THRESHOLD
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.LOCK_DARK_TIMEOUT_NS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MANUAL_SINGLE_LANE_LOCK_DARK_TIMEOUT_NS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MAX_SLOT_COUNT
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_LOCK_MOD_DELTA
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_LOCK_SLOT_CONTRAST
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_MOD_SPAN
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.MIN_PEDESTAL_TRACK_CONTRAST
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.SCALE_DEADBAND
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.SINGLE_LANE_LOCK_DARK_TIMEOUT_NS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.SLOT_BASELINE_TAU_MS
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripTrackerConfig.VALLEY_PROBE_FRACS
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Pure 60 fps modulation-gated visual tracker and viewport projector for a locked [StripModel].
 *
 * Handles per-slot centroid measurement, fast visual cutout shift recovery, `±1 * pitch`
 * off-by-one slip recovery, diffused-bar valley detection, damped 2D similarity re-anchoring,
 * and projection to [BlobDetectionResult.Locked].
 */
internal class LockedStripTracker(
    private val grid: ModulationGridTracker,
) {

    // Reusable scratch arrays for zero-allocation tracking per frame (supports up to 64 lanes).
    private val slotMeasX = FloatArray(MAX_SLOT_COUNT)
    private val slotMeasY = FloatArray(MAX_SLOT_COUNT)
    private val slotContrast = FloatArray(MAX_SLOT_COUNT)
    private val modPeakScratch = FloatArray(2)

    fun trackLockedStrip(
        frame: LuminanceFrame,
        model: StripModel,
        discoveryListening: Boolean,
        manualSingleLane: Boolean = false,
    ): Boolean {
        val uw = frame.uprightWidth.toFloat()
        val uh = frame.uprightHeight.toFloat()
        val slotCount = model.slotCount
        val lastSlot = model.lastSlot

        // For 1-lane tracking, apply gyroscope feed-forward motion prediction before visual
        // measurement so handheld rotation while the LED is OFF keeps the ROI on target.
        if (slotCount == 1 && (frame.gyroShiftNormX != 0f || frame.gyroShiftNormY != 0f)) {
            model.centerX = (model.centerX + frame.gyroShiftNormX * uw).coerceIn(0f, (uw - 1f).coerceAtLeast(0f))
            model.centerY = (model.centerY + frame.gyroShiftNormY * uh).coerceIn(0f, (uh - 1f).coerceAtLeast(0f))
            model.recomputeSlotCoords()
        }

        // Bail out if strip drifted completely out of view.
        if (model.centerX < -model.pitchPx || model.centerX > uw + model.pitchPx ||
            model.centerY < -model.pitchPx || model.centerY > uh + model.pitchPx
        ) {
            return false
        }

        // Step 1: Fine local centroid measurements around each predicted slot with boundary-bleed
        // rejection so a bright HIGH neighbor cannot pull an adjacent dim LOW blob's centroid.
        val perpX = -model.dirY
        val perpY = model.dirX
        val minDim = min(uw, uh)
        val multiLaneSearchRadius = (model.pitchPx * 0.42f).coerceIn(3f, 48f)
        val singleLaneUngatedSearchRadius = max(model.pitchPx * 0.75f, 16f).coerceIn(10f, 28f)
        val singleLaneModGatedSearchRadius = if (manualSingleLane) {
            max(model.pitchPx * 1.60f, minDim * 0.12f).coerceIn(28f, 110f)
        } else {
            max(model.pitchPx * 1.25f, minDim * 0.08f).coerceIn(20f, 76f)
        }
        val litThreshold = if (model.hasPedestal) {
            max(
                MIN_PEDESTAL_TRACK_CONTRAST,
                min(model.pedestalContrast * 0.48f, model.peakContrast * 0.16f),
            )
        } else {
            max(18f, model.peakContrast * 0.16f)
        }

        val modGridFresh = grid.isModGridFresh(frame.timestampNs)

        var litCount = 0
        var litContrastSum = 0f
        var minLitContrast = Float.MAX_VALUE
        var maxLitContrast = 0f

        fun measureAllSlots() {
            litCount = 0
            litContrastSum = 0f
            minLitContrast = Float.MAX_VALUE
            maxLitContrast = 0f
            for (i in 0 until slotCount) {
                val px = model.slotX[i]
                val py = model.slotY[i]
                val perpBg = StripGeometryFitter.samplePerpendicularBackground(
                    frame, px, py, perpX, perpY, model.pitchPx,
                )
                val bg = max(perpBg, model.slotPcbBg[i])
                val slotMinModSpan = if (modGridFresh) {
                    val localMod = grid.sampleModSpanAt(px, py)
                    if (localMod >= MIN_MOD_SPAN * 0.45f || (slotCount == 1 && grid.hasFreshHighDiff(frame.timestampNs))) {
                        MIN_MOD_SPAN * 0.40f
                    } else {
                        0f
                    }
                } else {
                    0f
                }
                val slotSearchRadius = when {
                    slotCount > 1 -> multiLaneSearchRadius
                    slotMinModSpan > 0f -> singleLaneModGatedSearchRadius
                    else -> singleLaneUngatedSearchRadius
                }
                val meas = StripGeometryFitter.measureLocalCentroid(
                    frame = frame,
                    predX = px,
                    predY = py,
                    searchRadiusPx = slotSearchRadius,
                    localBg = bg,
                    axisDirX = if (slotCount == 1) 0f else model.dirX,
                    axisDirY = if (slotCount == 1) 0f else model.dirY,
                    minModSpan = slotMinModSpan,
                    grid = grid,
                )
                slotContrast[i] = meas.contrast
                if (meas.contrast >= litThreshold) {
                    model.slotLit[i] = true
                    slotMeasX[i] = meas.cx
                    slotMeasY[i] = meas.cy
                    litCount++
                    litContrastSum += meas.contrast
                    if (meas.contrast < minLitContrast) minLitContrast = meas.contrast
                    if (meas.contrast > maxLitContrast) maxLitContrast = meas.contrast
                } else {
                    model.slotLit[i] = false
                }
            }
        }

        measureAllSlots()

        // Step 2: Fast visual shift recovery if hand moved further than searchRadius during a dark
        // cell or sudden jerk, or if a multi-lane lock slipped off-by-one along the strip axis.
        // Require >= 2 consecutive partial-lit discovery frames before invoking recenter so a
        // 1-frame rolling-shutter transition across a tilted square strip never triggers a jump.
        if (discoveryListening && slotCount >= 2 && litCount in 1 until slotCount) {
            model.consecutivePartialDiscoveryFrames++
        } else {
            model.consecutivePartialDiscoveryFrames = 0
        }
        val recenterDropThreshold = max(1, slotCount - max(1, slotCount / 4))
        val discoveryPartialDrop = discoveryListening &&
            slotCount >= 2 &&
            litCount in 1 until slotCount &&
            model.consecutivePartialDiscoveryFrames >= 2
        if (litCount == 0 || (model.hasPedestal && litCount < recenterDropThreshold) || discoveryPartialDrop) {
            val recovered = if (slotCount == 1 && litCount == 0) {
                trySingleLaneModulationRecenter(
                    frame = frame,
                    model = model,
                    perpX = perpX,
                    perpY = perpY,
                    litThreshold = litThreshold,
                    manualSingleLane = manualSingleLane,
                ) || tryVisualCutoutRecenter(
                    frame = frame,
                    model = model,
                    perpX = perpX,
                    perpY = perpY,
                    litThreshold = litThreshold,
                    minMatchesOverride = 0,
                    allowPartialAlongShift = true,
                )
            } else {
                val minMatchesRequired = if (litCount > 0) {
                    max(litCount + 1, if (discoveryPartialDrop) slotCount else min(2, slotCount))
                } else if (discoveryListening && slotCount >= 2) {
                    max(min(2, slotCount), (slotCount * 3 + 3) / 4)
                } else {
                    0
                }
                tryVisualCutoutRecenter(
                    frame = frame,
                    model = model,
                    perpX = perpX,
                    perpY = perpY,
                    litThreshold = litThreshold,
                    minMatchesOverride = minMatchesRequired,
                    allowPartialAlongShift = litCount == 0,
                )
            }
            if (recovered) {
                model.consecutivePartialDiscoveryFrames = 0
                measureAllSlots()
            }
        }

        // Step 2b: Instant ±1*pitch off-by-one slip recovery when an end slot is dark while other
        // slot(s) are lit (e.g., 2-lane lock shifted onto [empty, LED 0] instead of [LED 0, LED 1]).
        // Strictly requires the shifted alignment to yield MORE lit modulating slots so neither
        // legitimate partial payload frames nor nearby static bright lights can trigger a shift.
        if (slotCount >= 2 && litCount in 1 until slotCount && (!model.slotLit[0] || !model.slotLit[lastSlot])) {
            val snapped = tryPitchSlipRecovery(
                frame = frame,
                model = model,
                perpX = perpX,
                perpY = perpY,
                litThreshold = litThreshold,
                currentLitCount = litCount,
                modGridFresh = modGridFresh,
            )
            if (snapped) {
                measureAllSlots()
            }
        }

        // Track whether each locked slot is actively modulating (flickering) vs. statically bright
        // or stranded in empty space so static/misaligned locks yield promptly during discovery.
        val envDtMs = if (model.lastSlotEnvTimestampNs > 0L && frame.timestampNs > model.lastSlotEnvTimestampNs) {
            ((frame.timestampNs - model.lastSlotEnvTimestampNs) / 1_000_000f).coerceIn(1f, 200f)
        } else {
            16.67f
        }
        model.lastSlotEnvTimestampNs = frame.timestampNs
        val envAlpha = (envDtMs / SLOT_BASELINE_TAU_MS).coerceIn(0.02f, 0.35f)
        var slotModulatedThisFrame = false
        var hasCleanDarkSlot = false
        val trackRgbChannels = frame.hasColorPlanes
        for (i in 0 until slotCount) {
            val curC = slotContrast[i]
            if (curC < MIN_PEDESTAL_TRACK_CONTRAST * 0.5f) {
                hasCleanDarkSlot = true
            }
            val rgbPacked = if (trackRgbChannels) {
                val sx = (if (model.slotLit[i]) slotMeasX[i] else model.slotX[i]).toInt()
                val sy = (if (model.slotLit[i]) slotMeasY[i] else model.slotY[i]).toInt()
                frame.sampleUprightRgb(sx, sy)
            } else {
                0
            }
            val curR = ((rgbPacked ushr 16) and 0xFF).toFloat()
            val curG = ((rgbPacked ushr 8) and 0xFF).toFloat()
            val curB = (rgbPacked and 0xFF).toFloat()

            if (!model.slotBaselineInitialized) {
                model.slotBaseline[i] = curC
                if (trackRgbChannels) {
                    model.slotBaselineR[i] = curR
                    model.slotBaselineG[i] = curG
                    model.slotBaselineB[i] = curB
                }
            } else {
                var delta = abs(curC - model.slotBaseline[i])
                if (trackRgbChannels) {
                    val dr = abs(curR - model.slotBaselineR[i])
                    val dg = abs(curG - model.slotBaselineG[i])
                    val db = abs(curB - model.slotBaselineB[i])
                    val rgbDelta = max(dr, max(dg, db))
                    if (rgbDelta > delta) delta = rgbDelta
                }
                if (delta >= MIN_LOCK_MOD_DELTA) {
                    slotModulatedThisFrame = true
                    model.slotLastModulatedNs[i] = frame.timestampNs
                }
                model.slotBaseline[i] += (curC - model.slotBaseline[i]) * envAlpha
                if (trackRgbChannels) {
                    model.slotBaselineR[i] += (curR - model.slotBaselineR[i]) * envAlpha
                    model.slotBaselineG[i] += (curG - model.slotBaselineG[i]) * envAlpha
                    model.slotBaselineB[i] += (curB - model.slotBaselineB[i]) * envAlpha
                }
            }
        }
        model.slotBaselineInitialized = true
        if (slotModulatedThisFrame) {
            model.lastModulatedTimestampNs = frame.timestampNs
        }
        if (litCount == 0 || hasCleanDarkSlot) {
            // A true black OFF state proves this emitter modulates down to black (not a non-zero
            // LOW pedestal). Prevent RGB color brightness differences (e.g. White vs pure Blue)
            // from falsely tripping pedestal mode!
            model.lastDarkOffTimestampNs = frame.timestampNs
            model.hasPedestal = false
            model.pedestalContrast = 0f
        }

        if (litCount > 0) {
            model.lastLitTimestampNs = frame.timestampNs
            val frameMeanContrast = litContrastSum / litCount
            val recentBlackOff = model.lastDarkOffTimestampNs > 0L &&
                (frame.timestampNs - model.lastDarkOffTimestampNs) < BLACK_OFF_PEDESTAL_SUPPRESS_NS
            if (litCount == slotCount && minLitContrast >= MIN_PEDESTAL_TRACK_CONTRAST && !recentBlackOff) {
                if (maxLitContrast >= minLitContrast * 1.45f) {
                    model.hasPedestal = true
                    model.pedestalContrast = if (model.pedestalContrast > 0f) {
                        model.pedestalContrast * 0.85f + minLitContrast * 0.15f
                    } else {
                        minLitContrast
                    }
                    model.peakContrast = model.peakContrast * 0.85f + maxLitContrast * 0.15f
                } else if (model.peakContrast > frameMeanContrast * 1.45f) {
                    model.hasPedestal = true
                    model.pedestalContrast = if (model.pedestalContrast > 0f) {
                        model.pedestalContrast * 0.85f + frameMeanContrast * 0.15f
                    } else {
                        frameMeanContrast
                    }
                } else {
                    model.peakContrast = model.peakContrast * 0.85f + frameMeanContrast * 0.15f
                    if (model.hasPedestal && model.pedestalContrast > 0f && frameMeanContrast < model.pedestalContrast * 1.25f) {
                        model.pedestalContrast = model.pedestalContrast * 0.85f + frameMeanContrast * 0.15f
                    }
                }
            } else {
                model.peakContrast = model.peakContrast * 0.85f + maxLitContrast * 0.15f
            }
        } else {
            val darkDurationNs = frame.timestampNs - model.lastLitTimestampNs
            val darkTimeoutNs = when {
                slotCount == 1 && manualSingleLane -> MANUAL_SINGLE_LANE_LOCK_DARK_TIMEOUT_NS
                slotCount == 1 -> SINGLE_LANE_LOCK_DARK_TIMEOUT_NS
                else -> LOCK_DARK_TIMEOUT_NS
            }
            return darkDurationNs <= darkTimeoutNs
        }

        // Step 3: Damped visual re-anchoring (SNR-weighted 2D similarity fit when >= 2 spaced slots
        // are lit, or translation-only when only 1 slot is lit).
        val frameValleyRatio = if (slotCount >= 2 && litCount == slotCount) {
            val frameMeanContrast = (litContrastSum / litCount).coerceAtLeast(1f)
            val useFullResLuma = frame.hasColorPlanes
            var slotYContrastSum = 0f
            if (useFullResLuma) {
                for (s in 0 until slotCount) {
                    val sx = model.slotX[s].toInt()
                    val sy = model.slotY[s].toInt()
                    val sY = frame.sampleUprightPixel(sx, sy).toFloat()
                    slotYContrastSum += (sY - model.slotPcbBg[s]).coerceAtLeast(0f)
                }
            }
            val meanSlotYContrast = slotYContrastSum / slotCount
            var gapContrastSum = 0f
            var gapYContrastSum = 0f
            for (g in 0 until lastSlot) {
                val x0 = model.slotX[g]
                val y0 = model.slotY[g]
                val dxGap = model.slotX[g + 1] - x0
                val dyGap = model.slotY[g + 1] - y0
                val pcbMid = (model.slotPcbBg[g] + model.slotPcbBg[g + 1]) * 0.5f
                // Probe 9 points across the inter-slot valley [0.38..0.62] and take the minimum
                // contrast so separated wide square tiles with narrow dark gaps (~10-15% of pitch)
                // are not misclassified as continuous diffused bars when slightly off-center.
                var minGapContrast = Float.MAX_VALUE
                var minGapYContrast = Float.MAX_VALUE
                for (t in VALLEY_PROBE_FRACS) {
                    val mx = x0 + dxGap * t
                    val my = y0 + dyGap * t
                    val gPerpBg = StripGeometryFitter.samplePerpendicularBackground(
                        frame, mx, my, perpX, perpY, model.pitchPx,
                    )
                    val gBg = max(gPerpBg, pcbMid)
                    val gVal = frame.sampleUprightPeakChannel(mx.toInt(), my.toInt()).toFloat()
                    val c = (gVal - gBg).coerceAtLeast(0f)
                    if (c < minGapContrast) minGapContrast = c
                    if (useFullResLuma) {
                        val gY = frame.sampleUprightPixel(mx.toInt(), my.toInt()).toFloat()
                        val cy = (gY - gBg).coerceAtLeast(0f)
                        if (cy < minGapYContrast) minGapYContrast = cy
                    }
                }
                gapContrastSum += minGapContrast
                if (useFullResLuma) gapYContrastSum += minGapYContrast
            }
            val peakRatio = ((gapContrastSum / lastSlot) / frameMeanContrast).coerceIn(0f, 1f)
            // On YUV420 color frames, 2x2 subsampled U/V chroma bleeds across narrow 2-4 px dark
            // gaps between saturated tiles and creates fake R/G/B ringing inside pitch-black gaps.
            // Cross-check with full-resolution Y luma whenever slots have clear Y contrast.
            val ratio = if (useFullResLuma && meanSlotYContrast >= MIN_LOCK_SLOT_CONTRAST) {
                val yRatio = ((gapYContrastSum / lastSlot) / meanSlotYContrast).coerceIn(0f, 1f)
                min(peakRatio, yRatio)
            } else {
                peakRatio
            }
            // Update smoothed ALL-HIGH inter-slot valley ratio when all lanes are brightly lit.
            // Decay downward faster than upward so an initially high coarse-grid valley estimate on
            // tightly spaced square tiles drops cleanly to ~0 once full-resolution gaps are probed.
            if (frameMeanContrast >= max(MIN_LOCK_SLOT_CONTRAST, model.peakContrast * 0.55f)) {
                model.interSlotValleyRatio = if (model.interSlotValleyRatio > 0f) {
                    if (ratio < model.interSlotValleyRatio) {
                        model.interSlotValleyRatio * 0.40f + ratio * 0.60f
                    } else {
                        model.interSlotValleyRatio * 0.70f + ratio * 0.30f
                    }
                } else {
                    ratio
                }
                model.isDiffusedBar = model.interSlotValleyRatio > DIFFUSED_BAR_VALLEY_THRESHOLD
            }
            ratio
        } else {
            0f
        }
        val useInteriorOnlyForScale = slotCount >= 4 && litCount == slotCount && frameValleyRatio > 0.45f
        // On a continuous diffused bar, a dim LOW slot sitting beside a bright HIGH slot often
        // exceeds litThreshold purely from optical bleed, and its local centroid is pulled hard
        // toward the bright neighbor. Exclude bleed-dominated dim slots from geometry fitting.
        val diffusedMinFitContrast = if (model.isDiffusedBar && slotCount >= 2) {
            maxLitContrast * 0.62f
        } else {
            0f
        }

        var fitCount = 0
        var fitFirst = -1
        var fitLast = -1
        for (i in 0 until slotCount) {
            if (!model.slotLit[i]) continue
            if (slotContrast[i] < diffusedMinFitContrast) continue
            if (useInteriorOnlyForScale && (i == 0 || i == lastSlot)) continue
            fitCount++
            if (fitFirst == -1) fitFirst = i
            fitLast = i
        }

        val rollingShutterPartialDiscovery = discoveryListening && slotCount >= 2 && litCount < slotCount
        val minFitSpan = if (useInteriorOnlyForScale || slotCount == 2) 1 else 2
        if (!rollingShutterPartialDiscovery && fitCount >= 2 && (fitLast - fitFirst) >= minFitSpan) {
            val weightNorm = max(30f, maxLitContrast)
            var wSum = 0f
            var predMeanX = 0f
            var predMeanY = 0f
            var measMeanX = 0f
            var measMeanY = 0f
            for (i in 0 until slotCount) {
                if (!model.slotLit[i]) continue
                if (slotContrast[i] < diffusedMinFitContrast) continue
                if (useInteriorOnlyForScale && (i == 0 || i == lastSlot)) continue
                val wi = (0.55f + 0.45f * (slotContrast[i] / weightNorm).coerceIn(0f, 1f))
                wSum += wi
                predMeanX += model.slotX[i] * wi
                predMeanY += model.slotY[i] * wi
                measMeanX += slotMeasX[i] * wi
                measMeanY += slotMeasY[i] * wi
            }
            predMeanX /= wSum
            predMeanY /= wSum
            measMeanX /= wSum
            measMeanY /= wSum

            var denom = 0f
            var numA = 0f
            var numB = 0f
            for (i in 0 until slotCount) {
                if (!model.slotLit[i]) continue
                if (slotContrast[i] < diffusedMinFitContrast) continue
                if (useInteriorOnlyForScale && (i == 0 || i == lastSlot)) continue
                val wi = (0.55f + 0.45f * (slotContrast[i] / weightNorm).coerceIn(0f, 1f))
                val px = model.slotX[i] - predMeanX
                val py = model.slotY[i] - predMeanY
                val mx = slotMeasX[i] - measMeanX
                val my = slotMeasY[i] - measMeanY
                denom += wi * (px * px + py * py)
                numA += wi * (px * mx + py * my)
                numB += wi * (px * my - py * mx)
            }

            if (denom > 4f) {
                val a = numA / denom
                val b = numB / denom
                val rawScale = hypot(a.toDouble(), b.toDouble()).toFloat().coerceIn(0.94f, 1.06f)
                val rawDTheta = atan2(b, a).coerceIn(-0.10f, 0.10f)

                // On a continuous diffused bar, mutual Gaussian overlap between adjacent HIGH slots
                // pulls outer slot centroids inward (biasing rawScale < 1). Suppress bleed-induced
                // scale shrinkage while keeping full translation & rotation tracking.
                val suppressDiffusedShrink = model.isDiffusedBar &&
                    (frameValleyRatio > 0.45f || fitCount < slotCount) &&
                    rawScale < 1f
                val effectiveRawScale = if (abs(rawScale - 1f) < SCALE_DEADBAND || suppressDiffusedShrink) {
                    1f
                } else {
                    rawScale
                }
                val dampScale = 1f + (effectiveRawScale - 1f) * 0.40f
                val dampTheta = rawDTheta * 0.50f
                val cosT = cos(dampTheta)
                val sinT = sin(dampTheta)

                val relCx = model.centerX - predMeanX
                val relCy = model.centerY - predMeanY
                val targetCx = measMeanX + dampScale * (relCx * cosT - relCy * sinT)
                val targetCy = measMeanY + dampScale * (relCx * sinT + relCy * cosT)

                val maxShift = model.pitchPx * 0.50f
                val tx = (targetCx - model.centerX).coerceIn(-maxShift, maxShift)
                val ty = (targetCy - model.centerY).coerceIn(-maxShift, maxShift)
                if (model.isDiffusedBar && fitCount < slotCount) {
                    val along = tx * model.dirX + ty * model.dirY
                    val perp = tx * perpX + ty * perpY
                    model.centerX += model.dirX * along * 0.18f + perpX * perp * 0.72f
                    model.centerY += model.dirY * along * 0.18f + perpY * perp * 0.72f
                } else {
                    model.centerX += tx * 0.72f
                    model.centerY += ty * 0.72f
                }

                val ndx = model.dirX * cosT - model.dirY * sinT
                val ndy = model.dirX * sinT + model.dirY * cosT
                val norm = hypot(ndx.toDouble(), ndy.toDouble()).toFloat().coerceAtLeast(1e-5f)
                model.dirX = ndx / norm
                model.dirY = ndy / norm

                val minHalfLen = (model.anchorHalfLengthPx * 0.85f).coerceAtLeast(6f)
                val maxHalfLen = (model.anchorHalfLengthPx * 1.20f).coerceAtMost(max(uw, uh) * 0.65f)
                model.halfLengthPx = (model.halfLengthPx * dampScale).coerceIn(minHalfLen, maxHalfLen)
            }
        } else if (fitCount > 0 && !(discoveryListening && slotCount >= 2 && litCount < slotCount)) {
            var sumDx = 0f
            var sumDy = 0f
            for (i in 0 until slotCount) {
                if (!model.slotLit[i]) continue
                if (slotContrast[i] < diffusedMinFitContrast) continue
                sumDx += slotMeasX[i] - model.slotX[i]
                sumDy += slotMeasY[i] - model.slotY[i]
            }
            val maxShift = if (slotCount == 1) {
                max(model.pitchPx * 1.40f, if (manualSingleLane) 64f else 36f)
            } else {
                model.pitchPx * 0.40f
            }
            val tx = (sumDx / fitCount).coerceIn(-maxShift, maxShift)
            val ty = (sumDy / fitCount).coerceIn(-maxShift, maxShift)
            if (model.isDiffusedBar && slotCount >= 2 && fitCount < slotCount) {
                // On a continuous diffused bar during partial payload frames, strongly damp
                // along-axis translation so asymmetric neighbor bleed cannot creep the cutout
                // sideways toward whichever lane is currently HIGH, while keeping full
                // perpendicular tracking responsive.
                val along = tx * model.dirX + ty * model.dirY
                val perp = tx * perpX + ty * perpY
                model.centerX += model.dirX * along * 0.15f + perpX * perp * 0.55f
                model.centerY += model.dirY * along * 0.15f + perpY * perp * 0.55f
            } else {
                val gain = when {
                    slotCount == 1 && manualSingleLane -> 0.90f
                    slotCount == 1 -> 0.80f
                    else -> 0.55f
                }
                model.centerX += tx * gain
                model.centerY += ty * gain
            }
        }

        model.recomputeSlotCoords()
        return true
    }

    fun buildLockedResult(
        frame: LuminanceFrame,
        model: StripModel,
        expectedLaneCount: Int?,
        manualSingleLane: Boolean = false,
    ): BlobDetectionResult.Locked {
        val slotCount = model.slotCount
        val lastSlot = model.lastSlot
        val invW = 1f / (frame.uprightWidth - 1).coerceAtLeast(1)
        val invH = 1f / (frame.uprightHeight - 1).coerceAtLeast(1)
        val slotRadiusUprightPx = if (slotCount == 1) {
            max(model.pitchPx * 0.65f, 12f).coerceIn(8f, 48f)
        } else {
            (model.pitchPx * 0.35f).coerceIn(2.0f, 48f)
        }
        val minVpRadius = if (slotCount > 8) 0.005f else 0.014f
        val slotRadiusViewport = frame.uprightPixelRadiusToViewportRadius(slotRadiusUprightPx)
            .coerceIn(minVpRadius, 0.095f)

        val logicalLaneCount = when {
            slotCount == 1 || expectedLaneCount == 1 -> 1
            expectedLaneCount != null && slotCount > expectedLaneCount && slotCount % expectedLaneCount == 0 -> expectedLaneCount
            else -> slotCount
        }
        val groupSize = (slotCount / logicalLaneCount).coerceAtLeast(1)

        val regions = ArrayList<BlobRegion>(slotCount)
        for (i in 0 until slotCount) {
            val vp = frame.uprightNormalizedToViewport(
                model.slotX[i] * invW,
                model.slotY[i] * invH,
            )
            val laneIdx = if (logicalLaneCount == 1) 0 else i / groupSize
            regions.add(
                BlobRegion(
                    role = BlobRole.forIndex(laneIdx),
                    center = vp,
                    radius = slotRadiusViewport,
                    laneIndex = laneIdx,
                    label = if (logicalLaneCount == 1) "1L" else "L$laneIdx",
                ),
            )
        }

        // Tight rotated cutout quad around the N-blob strip (or full 1-lane lamp/strip span).
        val perpX = -model.dirY
        val perpY = model.dirX
        val padAlong = when {
            slotCount == 1 && manualSingleLane -> max(model.pitchPx.coerceAtMost(28f) * 0.88f, 14f)
            slotCount == 1 -> max(model.pitchPx.coerceAtMost(24f) * 0.70f, 10f)
            else -> model.pitchPx * 0.90f
        }
        val padPerp = when {
            slotCount == 1 && manualSingleLane -> max(model.pitchPx * 1.12f, 16f)
            slotCount == 1 -> max(model.pitchPx * 0.92f, 12f)
            else -> model.pitchPx * 1.10f
        }

        val startX: Float
        val startY: Float
        val endX: Float
        val endY: Float
        if (slotCount == 1) {
            val extent = model.halfLengthPx + padAlong
            startX = model.centerX - model.dirX * extent
            startY = model.centerY - model.dirY * extent
            endX = model.centerX + model.dirX * extent
            endY = model.centerY + model.dirY * extent
        } else {
            startX = model.slotX[0] - model.dirX * padAlong
            startY = model.slotY[0] - model.dirY * padAlong
            endX = model.slotX[lastSlot] + model.dirX * padAlong
            endY = model.slotY[lastSlot] + model.dirY * padAlong
        }

        fun toVp(ux: Float, uy: Float): NormalizedPoint =
            frame.uprightNormalizedToViewport(ux * invW, uy * invH)

        val p0 = toVp(startX - perpX * padPerp, startY - perpY * padPerp)
        val p1 = toVp(endX - perpX * padPerp, endY - perpY * padPerp)
        val p2 = toVp(endX + perpX * padPerp, endY + perpY * padPerp)
        val p3 = toVp(startX + perpX * padPerp, startY + perpY * padPerp)

        val angleDeg = (atan2(model.dirY.toDouble(), model.dirX.toDouble()) * 180.0 / PI).toFloat()
        var litCount = 0
        for (i in 0 until slotCount) {
            if (model.slotLit[i]) litCount++
        }

        val quad = StripCutoutQuad(
            p0 = p0,
            p1 = p1,
            p2 = p2,
            p3 = p3,
            axisDirX = model.dirX,
            axisDirY = model.dirY,
            pitchViewport = frame.uprightPixelRadiusToViewportRadius(model.pitchPx),
            angleDegrees = angleDeg,
            perspectiveC = model.perspectiveC,
        )

        return BlobDetectionResult.Locked(
            regions = regions,
            cutoutQuad = quad,
            axisDirX = model.dirX,
            axisDirY = model.dirY,
            pitchUprightPx = model.pitchPx,
            perspectiveC = model.perspectiveC,
            litSlotCount = litCount,
            slotOffBaselines = List(slotCount) { (model.slotPcbBg[it] / 255f).coerceIn(0f, 1f) },
            interSlotValleyRatio = model.interSlotValleyRatio,
        )
    }

    /**
     * Probes exact `±1 * pitch` along-axis shifts when an end slot is dark (`!slotLit[0]` or
     * `!slotLit[lastSlot]`) to recover instantly from off-by-one slips (e.g., 2-lane lock shifted
     * onto `[empty, LED 0]` instead of `[LED 0, LED 1]`). Accepts a shift only when it strictly
     * increases the lit slot count AND every newly covered slot is actively modulating.
     */
    private fun tryPitchSlipRecovery(
        frame: LuminanceFrame,
        model: StripModel,
        perpX: Float,
        perpY: Float,
        litThreshold: Float,
        currentLitCount: Int,
        modGridFresh: Boolean,
    ): Boolean {
        val slotCount = model.slotCount
        val lastSlot = model.lastSlot
        val halfPair = if (model.pitchPx >= 18f) min(model.pitchPx * 0.05f, 2f) else model.pitchPx * 0.14f
        val slipModThreshold = MIN_MOD_SPAN * 0.45f

        var bestSign = 0
        var bestMatches = currentLitCount
        var bestContrastSum = 0f

        for (sign in intArrayOf(1, -1)) {
            if (sign == 1 && model.slotLit[0]) continue
            if (sign == -1 && model.slotLit[lastSlot]) continue

            val shiftX = model.dirX * model.pitchPx * sign
            val shiftY = model.dirY * model.pitchPx * sign
            var matches = 0
            var contrastSum = 0f
            var newEndModOk = false
            val newEndSlot = if (sign == 1) lastSlot else 0

            for (i in 0 until slotCount) {
                val sx = model.slotX[i] + shiftX
                val sy = model.slotY[i] + shiftY
                if (sx < 0f || sx >= frame.uprightWidth || sy < 0f || sy >= frame.uprightHeight) {
                    continue
                }
                val vCenter = frame.sampleUprightPeakChannel(sx.toInt(), sy.toInt())
                val v = if (halfPair >= 1f) {
                    val vLeft = frame.sampleUprightPeakChannel((sx - model.dirX * halfPair).toInt(), (sy - model.dirY * halfPair).toInt())
                    val vRight = frame.sampleUprightPeakChannel((sx + model.dirX * halfPair).toInt(), (sy + model.dirY * halfPair).toInt())
                    max(vCenter, max(vLeft, vRight)).toFloat()
                } else {
                    vCenter.toFloat()
                }
                val perpBg = StripGeometryFitter.samplePerpendicularBackground(frame, sx, sy, perpX, perpY, model.pitchPx)
                val c = v - max(perpBg, model.slotPcbBg[i])
                if (c >= litThreshold) {
                    val modOk = !modGridFresh || grid.sampleModSpanAt(sx, sy) >= slipModThreshold
                    if (modOk) {
                        matches++
                        contrastSum += c
                        if (i == newEndSlot) newEndModOk = true
                    }
                }
            }

            if (newEndModOk && (matches > bestMatches || (matches == bestMatches && matches > currentLitCount && contrastSum > bestContrastSum))) {
                bestSign = sign
                bestMatches = matches
                bestContrastSum = contrastSum
            }
        }

        if (bestSign != 0) {
            model.centerX += model.dirX * model.pitchPx * bestSign
            model.centerY += model.dirY * model.pitchPx * bestSign
            model.recomputeSlotCoords()
            return true
        }
        return false
    }

    /**
     * Fast visual cutout shift recovery when the user moves the phone faster than `searchRadius`
     * (e.g. during a dark cell). Searches up to ±1.85*pitch perpendicular to the strip (zero
     * aliasing) and ±0.62*pitch along the strip (or ±1.65*pitch if all N blobs match).
     */
    private fun tryVisualCutoutRecenter(
        frame: LuminanceFrame,
        model: StripModel,
        perpX: Float,
        perpY: Float,
        litThreshold: Float,
        minMatchesOverride: Int = 0,
        allowPartialAlongShift: Boolean = true,
    ): Boolean {
        val slotCount = model.slotCount
        val step = (model.pitchPx * 0.22f).coerceIn(2.5f, 8f)
        val maxPerp = model.pitchPx * 1.85f
        val maxAlong = model.pitchPx * 1.65f
        val safePartialAlong = if (allowPartialAlongShift) model.pitchPx * 0.62f else model.pitchPx * 0.28f
        // Keep the probe tight on large-pitch emitters (such as wide square tiles with narrow
        // ~10-15% dark gaps) so a ±0.5*pitch shift cannot bridge across gaps and fake extra matches.
        val halfPair = if (model.pitchPx >= 18f) min(step * 0.28f, model.pitchPx * 0.05f) else model.pitchPx * 0.14f
        val modGridFresh = grid.isModGridFresh(frame.timestampNs)
        val requireMod = modGridFresh && (slotCount == 1 || grid.hasFreshHighDiff(frame.timestampNs))
        val recenterModThreshold = MIN_MOD_SPAN * 0.50f

        var bestScore = 0f
        var bestDx = 0f
        var bestDy = 0f

        var dp = -maxPerp
        while (dp <= maxPerp + 0.5f) {
            var da = -maxAlong
            while (da <= maxAlong + 0.5f) {
                val shiftX = model.dirX * da + perpX * dp
                val shiftY = model.dirY * da + perpY * dp
                var matches = 0
                var modMatches = 0
                var contrastSum = 0f
                for (i in 0 until slotCount) {
                    val sx = model.slotX[i] + shiftX
                    val sy = model.slotY[i] + shiftY
                    val modSpan = if (modGridFresh) grid.sampleModSpanAt(sx, sy) else 0f
                    if (requireMod && slotCount == 1 && modSpan < recenterModThreshold) {
                        continue
                    }
                    val vCenter = frame.sampleUprightPeakChannel(sx.toInt(), sy.toInt())
                    val v = if (halfPair >= 1f) {
                        val vLeft = frame.sampleUprightPeakChannel((sx - model.dirX * halfPair).toInt(), (sy - model.dirY * halfPair).toInt())
                        val vRight = frame.sampleUprightPeakChannel((sx + model.dirX * halfPair).toInt(), (sy + model.dirY * halfPair).toInt())
                        max(vCenter, max(vLeft, vRight)).toFloat()
                    } else {
                        vCenter.toFloat()
                    }
                    val perpBg = StripGeometryFitter.samplePerpendicularBackground(frame, sx, sy, perpX, perpY, model.pitchPx)
                    val c = v - max(perpBg, model.slotPcbBg[i])
                    if (c >= litThreshold) {
                        matches++
                        if (modSpan >= recenterModThreshold) modMatches++
                        contrastSum += c
                    }
                }
                val baseRequired = if (abs(da) <= safePartialAlong) {
                    min(2, slotCount)
                } else {
                    slotCount
                }
                val requiredMatches = max(baseRequired, minMatchesOverride)
                val valid = matches >= requiredMatches && (!requireMod || modMatches >= min(requiredMatches, slotCount))
                if (valid) {
                    val distPenalty = 1f + 0.08f * (abs(da) + abs(dp)) / model.pitchPx
                    val modBonus = if (modGridFresh) modMatches * 35f else 0f
                    val score = (matches * 40f + modBonus + contrastSum) / distPenalty
                    if (score > bestScore) {
                        bestScore = score
                        bestDx = shiftX
                        bestDy = shiftY
                    }
                }
                da += step
            }
            dp += step
        }

        if (bestScore > 0f) {
            model.centerX += bestDx
            model.centerY += bestDy
            model.recomputeSlotCoords()
            return true
        }
        return false
    }

    /**
     * Wide-radius, modulation-gated shift recovery specifically for single-lane (`1x`) targets.
     *
     * When a single LED turns OFF and the phone moves before the next lit cell, the LED can
     * reappear well outside the tight local centroid window. Because `1x` has no neighboring lanes
     * to alias against, we scan the downsampled modulation grid for the nearest actively
     * modulating bright cluster (strictly ignoring static bright distractors whose `modSpan` is
     * zero) and refine it to sub-pixel accuracy.
     */
    private fun trySingleLaneModulationRecenter(
        frame: LuminanceFrame,
        model: StripModel,
        perpX: Float,
        perpY: Float,
        litThreshold: Float,
        manualSingleLane: Boolean,
    ): Boolean {
        if (!grid.isModGridFresh(frame.timestampNs)) return false
        val uw = frame.uprightWidth.toFloat()
        val uh = frame.uprightHeight.toFloat()
        val maxDistPx = if (manualSingleLane) {
            hypot(uw.toDouble(), uh.toDouble()).toFloat() * 0.65f
        } else {
            max(model.pitchPx * 4.5f, min(uw, uh) * 0.28f)
        }
        val minModSpan = MIN_MOD_SPAN * 0.50f
        val minBrightExcess = max(MIN_MOD_SPAN * 0.45f, litThreshold * 0.65f)
        val found = grid.findNearestModulatingBrightPeak(
            refX = model.centerX,
            refY = model.centerY,
            maxDistPx = maxDistPx,
            minModSpan = minModSpan,
            minBrightExcess = minBrightExcess,
            outXy = modPeakScratch,
        )
        if (!found) return false

        val candX = modPeakScratch[0]
        val candY = modPeakScratch[1]
        val perpBg = StripGeometryFitter.samplePerpendicularBackground(
            frame, candX, candY, perpX, perpY, model.pitchPx,
        )
        val refineRadius = max(model.pitchPx * 0.90f, grid.gridStep * 3f).coerceIn(12f, 44f)
        val meas = StripGeometryFitter.measureLocalCentroid(
            frame = frame,
            predX = candX,
            predY = candY,
            searchRadiusPx = refineRadius,
            localBg = perpBg,
            minModSpan = MIN_MOD_SPAN * 0.40f,
            grid = grid,
        )
        if (meas.contrast < litThreshold * 0.80f) return false

        model.centerX = meas.cx
        model.centerY = meas.cy
        model.slotPcbBg[0] = perpBg
        model.recomputeSlotCoords()
        return true
    }
}
