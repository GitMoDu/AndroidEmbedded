package com.dogecoding.android_embedded.inertia.components.optical_output.vision

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Real-time flicker-first optical strip/lamp detector and handheld stabilizer/tracker for
 * Discovery v5 profiles (`1, 2, 4, 8, 16, 32, 64` lanes).
 *
 * Lifecycle:
 * 1. **SEARCHING (Flicker-first acquisition):**
 *    Downsamples the upright Y-plane to ~160x120 and maintains both a slow background EMA
 *    (`diff = Y - bg`) and a per-cell decaying modulation envelope (`modMax - modMin`) so static
 *    room lights, windows, monitors, and white strip PCBs cancel out completely. Acquires ONLY on
 *    temporal modulation:
 *    - `N` collinear flashing peaks fitted with a closed-form **1D projective foreshortening model**
 *      `u(s) = (p0 + p1 * s) / (1 + c * s)` (handling arbitrary scale, rotation & 3D perspective tilt), OR
 *    - coalesced 2-LED pairs (e.g. `BlobLeds = 2, GapLeds = 1`), OR
 *    - an elongated flashing bar fallback if adjacent `GapLeds = 0` LEDs slightly bloom together, OR
 *    - any localized in-phase flickering source (1-LED bulb, 2-LED strip, 15-LED monochrome strip)
 *      once a genuine `HIGH <-> LOW` flicker cycle is observed.
 * 2. **LOCKED (Modulation-gated 60 fps visual tracking):**
 *    Re-anchors visually via damped 2D similarity / translation updates while gating local
 *    centroiding and shift recovery against the live temporal modulation grid so nearby static
 *    high-brightness objects cannot pull or hijack the lock. Non-modulating static locks promptly
 *    yield to active flickers elsewhere (350 ms) or release after idle timeout (2.5 s).
 */
class OpticalStripTracker : BlobDetector {

    private data class Peak(
        val x: Float,
        val y: Float,
        val diff: Float,
    )

    private class StripModel(
        val slotCount: Int,
        var centerX: Float,
        var centerY: Float,
        var dirX: Float,
        var dirY: Float,
        var halfLengthPx: Float, // p1 in u(s) = (p0 + p1*s)/(1 + c*s), s in [-1, 1]
        val anchorHalfLengthPx: Float,
        var perspectiveC: Float, // clamped to [-0.42, 0.42]
        var pitchPx: Float,
        var peakContrast: Float,
        var lastLitTimestampNs: Long,
        var hasPedestal: Boolean = false,
        var pedestalContrast: Float = 0f,
        var lastDarkOffTimestampNs: Long = 0L,
        var consecutivePartialDiscoveryFrames: Int = 0,
        var lastModulatedTimestampNs: Long = lastLitTimestampNs,
        var lastSlotEnvTimestampNs: Long = lastLitTimestampNs,
        var slotBaselineInitialized: Boolean = false,
        var isDiffusedBar: Boolean = false,
        var interSlotValleyRatio: Float = 0f,
        val slotX: FloatArray = FloatArray(slotCount),
        val slotY: FloatArray = FloatArray(slotCount),
        val slotPcbBg: FloatArray = FloatArray(slotCount),
        val slotBaseline: FloatArray = FloatArray(slotCount),
        val slotLastModulatedNs: LongArray = LongArray(slotCount) { lastLitTimestampNs },
    ) {
        val lastSlot: Int get() = slotCount - 1
        val pitchSpans: Float get() = if (slotCount <= 1) 1f else (slotCount - 1).toFloat()

        fun recomputeSlotCoords() {
            if (slotCount <= 1) {
                slotX[0] = centerX
                slotY[0] = centerY
                return
            }
            val c = if (slotCount <= 2) 0f else perspectiveC.coerceIn(-MAX_PERSPECTIVE_C, MAX_PERSPECTIVE_C)
            for (i in 0 until slotCount) {
                val s = (2 * i - lastSlot) / pitchSpans
                val u = (halfLengthPx * s) / (1f + c * s)
                slotX[i] = centerX + dirX * u
                slotY[i] = centerY + dirY * u
            }
            pitchPx = ((hypot(
                (slotX[lastSlot] - slotX[0]).toDouble(),
                (slotY[lastSlot] - slotY[0]).toDouble(),
            ).toFloat()) / pitchSpans).coerceAtLeast(3f)
        }
    }

    // Reusable downsampled search & full-frame discovery modulation buffers (allocated lazily once per resolution).
    private var gridW = 0
    private var gridH = 0
    private var gridStep = 1
    private var rawGrid = FloatArray(0)
    private var bgGrid = FloatArray(0)
    private var diffGrid = FloatArray(0)
    private var modMinGrid = FloatArray(0)
    private var modMaxGrid = FloatArray(0)
    private var lastHighDiffGrid = FloatArray(0)
    private var visitedGrid = BooleanArray(0)
    private var bfsQueue = IntArray(0)
    private var bgFramesInitialized = 0
    private var modInitialized = false
    private var lastModTimestampNs = 0L
    private var lastModActivityNs = 0L
    private var lastHighDiffTimestampNs = 0L
    private var lastHighDiffMax = 0f
    private var localizedFlickerState = 0 // 0 = unknown, 1 = HIGH, -1 = LOW
    private var localizedFlickerEdges = 0
    private var localizedFlickerLastEdgeNs = 0L
    private var lastGlobalDiscoveryBrightness: Float? = null
    private var discoveryListening = true

    // Optional target lane count supplied by v5 discovery descriptor (1, 2, 4, 8, 16, 32, or 64).
    private var expectedLaneCount: Int? = null

    // Active locked 1D strip model (null while searching).
    private var lockedModel: StripModel? = null

    // Reusable scratch arrays for zero-allocation tracking per frame (supports up to 64 lanes).
    private val slotMeasX = FloatArray(MAX_SLOT_COUNT)
    private val slotMeasY = FloatArray(MAX_SLOT_COUNT)
    private val slotLit = BooleanArray(MAX_SLOT_COUNT)
    private val slotContrast = FloatArray(MAX_SLOT_COUNT)

    val isLocked: Boolean
        get() = lockedModel != null

    override val globalDiscoveryBrightness: Float?
        get() = lastGlobalDiscoveryBrightness

    override fun setDiscoveryListening(active: Boolean) {
        discoveryListening = active
    }

    override fun setExpectedLaneCount(laneCount: Int?) {
        val normalized = laneCount?.takeIf { it in SUPPORTED_STRIP_COUNTS }
        if (normalized == expectedLaneCount) return
        expectedLaneCount = normalized
        val current = lockedModel
        if (normalized != null && current != null) {
            val compatiblePhysicalMultiple = current.slotCount >= normalized &&
                (current.slotCount % normalized == 0)
            if (!compatiblePhysicalMultiple) {
                lockedModel = null
                bgFramesInitialized = 0
            }
        }
    }

    override fun onDiscoveryValidated(laneCount: Int, frame: LuminanceFrame): BlobDetectionResult? {
        val normalized = laneCount.takeIf { it in SUPPORTED_STRIP_COUNTS } ?: return null
        expectedLaneCount = normalized

        if (normalized == 1) {
            // 1-lane monochrome: collapse any provisional multi-LED lock (e.g. 8 of 15 LEDs) OR
            // unlocked single-LED/bulb lamp into a true 1-slot lock wrapping ALL modulating pixels.
            val singleModel = buildSingleLaneModelFromDiscovery(frame)
            if (singleModel != null) {
                lockedModel = singleModel
                return buildLockedResult(frame, singleModel)
            }
            val current = lockedModel
            return if (current != null) buildLockedResult(frame, current) else null
        }

        // Multi-lane (2, 4, 8, 16, 32, 64): keep existing lock if its slot count is an exact
        // compatible multiple (M = k * N) AND its slots are actively modulating in the discovery
        // map; otherwise immediately build an exact N-lane lock from the fresh discovery HIGH map.
        val current = lockedModel
        if (current != null && current.slotCount >= normalized && (current.slotCount % normalized == 0)) {
            if (!hasFreshHighDiff(frame.timestampNs) || isModelModulatingInDiscovery(current)) {
                return buildLockedResult(frame, current)
            }
        }

        val multiModel = buildMultiLaneModelFromDiscovery(normalized, frame)
        if (multiModel != null) {
            if (hasFreshHighDiff(frame.timestampNs)) {
                val valley = measureGridInterSlotValleyRatio(multiModel, lastHighDiffGrid)
                if (valley > multiModel.interSlotValleyRatio) {
                    multiModel.interSlotValleyRatio = valley
                }
                if (valley > DIFFUSED_BAR_VALLEY_THRESHOLD) {
                    multiModel.isDiffusedBar = true
                }
            }
            lockedModel = multiModel
            return buildLockedResult(frame, multiModel)
        }

        // If we had an incompatible or non-modulating lock and couldn't build a replacement yet,
        // drop the stale lock so searchForStrip can acquire the validated lane count cleanly.
        val misalignedCurrent = current != null &&
            hasFreshHighDiff(frame.timestampNs) &&
            !isModelModulatingInDiscovery(current)
        if (current != null && (current.slotCount < normalized || current.slotCount % normalized != 0 || misalignedCurrent)) {
            lockedModel = null
            bgFramesInitialized = 0
        }
        return lockedModel?.let { buildLockedResult(frame, it) }
    }

    override fun detect(frame: LuminanceFrame): BlobDetectionResult {
        if (frame.uprightWidth < 32 || frame.uprightHeight < 32) {
            return BlobDetectionResult.NotDetected
        }

        // Keep the lightweight (~160x120) per-cell modulation grid live on every frame so locked
        // tracking always distinguishes true flickering sources from nearby static high brightnesses.
        updateModulationGrid(frame)

        val current = lockedModel
        if (current != null) {
            val stillValid = trackLockedStrip(frame, current)
            if (stillValid) {
                if (discoveryListening) {
                    val staticDurationNs = frame.timestampNs - current.lastModulatedTimestampNs
                    val activeFlickerElsewhere =
                        staticDurationNs >= STATIC_LOCK_YIELD_TO_FLICKER_NS &&
                            localizedFlickerEdges >= MIN_FLICKER_EDGES_TO_LOCK &&
                            hasFreshHighDiff(frame.timestampNs) &&
                            !isModelModulatingInDiscovery(current)
                    var deadSlots = 0
                    if (current.slotCount >= 2) {
                        for (i in 0 until current.slotCount) {
                            if (frame.timestampNs - current.slotLastModulatedNs[i] >= DEAD_SLOT_EVICT_NS) {
                                deadSlots++
                            }
                        }
                    }
                    val allowedDeadSlots = if (current.slotCount <= 4) 0 else max(1, current.slotCount / 8)
                    val hasDeadSlotWhileActive = current.slotCount >= 2 &&
                        deadSlots > allowedDeadSlots &&
                        (staticDurationNs < DEAD_SLOT_EVICT_NS || (hasFreshHighDiff(frame.timestampNs) && !isModelModulatingInDiscovery(current)))
                    val idleStaticExpired = staticDurationNs >= STATIC_LOCK_IDLE_TIMEOUT_NS
                    if (activeFlickerElsewhere || hasDeadSlotWhileActive || idleStaticExpired) {
                        lockedModel = null
                        if (activeFlickerElsewhere) {
                            expectedLaneCount = null
                        }
                        bgFramesInitialized = 0
                    } else {
                        return buildLockedResult(frame, current)
                    }
                } else {
                    return buildLockedResult(frame, current)
                }
            } else {
                // Lost lock (e.g., strip moved off-screen or dark > 1.4s) -> return to searching
                lockedModel = null
                bgFramesInitialized = 0
            }
        }

        // SEARCHING mode: acquire ONLY on temporal modulation / flickers (never static brightness).
        val acquired = searchForStrip(frame)
        if (acquired != null) {
            lockedModel = acquired
            return buildLockedResult(frame, acquired)
        }

        return BlobDetectionResult.NotDetected
    }

    override fun reset() {
        lockedModel = null
        expectedLaneCount = null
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
        discoveryListening = true
    }

    // ------------------------------------------------------------------------
    // FULL-FRAME DISCOVERY MODULATION GRID (Always-On Viewport Discovery)
    // ------------------------------------------------------------------------

    private fun ensureGridBuffers(uprightW: Int, uprightH: Int) {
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
        }
    }

    /**
     * Tracks per-cell decaying luminance envelopes `[modMinGrid, modMaxGrid]` across the entire
     * downsampled viewport so Discovery v5 is always listening regardless of lamp position, LED
     * count, or current lock state. Also snapshots [lastHighDiffGrid] on crisp HIGH discovery
     * frames so [onDiscoveryValidated] can lock onto the exact validated lane layout immediately.
     */
    private fun updateModulationGrid(frame: LuminanceFrame) {
        ensureGridBuffers(frame.uprightWidth, frame.uprightHeight)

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

        val isWideModulation = modCellCount > (size * 0.38f).toInt()
        val maxMove = max(posDeltaCells, negDeltaCells)
        val minMove = min(posDeltaCells, negDeltaCells)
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

    private fun hasFreshHighDiff(timestampNs: Long): Boolean =
        lastHighDiffTimestampNs > 0L &&
            (timestampNs - lastHighDiffTimestampNs) <= HIGH_DIFF_FRESHNESS_NS &&
            lastHighDiffMax >= MIN_MOD_SPAN &&
            gridW > 0 && gridH > 0 &&
            lastHighDiffGrid.size == gridW * gridH

    private fun isModelModulatingInDiscovery(model: StripModel): Boolean {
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

    private fun buildSingleLaneModelFromDiscovery(frame: LuminanceFrame): StripModel? {
        if (!hasFreshHighDiff(frame.timestampNs)) return null
        val w = gridW
        val h = gridH
        val size = w * h
        val step = gridStep
        val threshold = max(MIN_MOD_SPAN * 0.85f, lastHighDiffMax * 0.32f)

        var count = 0
        var wSum = 0f
        var meanX = 0f
        var meanY = 0f
        var sumXX = 0f
        var sumYY = 0f
        var sumXY = 0f

        for (i in 0 until size) {
            val wt = lastHighDiffGrid[i]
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
            val wt = lastHighDiffGrid[i]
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
        if (sampleHighDiffAt(anchorX, anchorY) < threshold * 0.75f) {
            anchorX = nearestActiveGx * step
            anchorY = nearestActiveGy * step
        }

        val halfPerpPx = ((vMax - vMin) * 0.5f * step + step * 1.5f).coerceAtLeast(10f)
        val maxPitchPx = min(frame.uprightWidth, frame.uprightHeight) * 0.42f
        val pitchPx = (halfPerpPx * 1.15f).coerceIn(12f, max(44f, maxPitchPx))
        val perpX = -dirY
        val perpY = dirX

        val perpBg = sampleModMinPerp(anchorX, anchorY, perpX, perpY, pitchPx)
        val measured = measureLocalCentroid(
            frame = frame,
            predX = anchorX,
            predY = anchorY,
            searchRadiusPx = max(pitchPx * 0.55f, 12f).coerceIn(8f, 36f),
            localBg = perpBg,
            minModSpan = MIN_MOD_SPAN * 0.45f,
        )
        if (measured.contrast >= MIN_PEDESTAL_SLOT_CONTRAST) {
            anchorX = measured.cx
            anchorY = measured.cy
        }

        val anchorOffsetAlong = abs((anchorX - meanX * step) * dirX + (anchorY - meanY * step) * dirY)
        val halfLenPx = max(8f, (uMax - uMin) * 0.5f * step + step * 1.5f + anchorOffsetAlong)
        val centerMin = sampleModMinAt(anchorX, anchorY)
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
            peakContrast = max(MIN_LOCK_SLOT_CONTRAST, lastHighDiffMax),
            lastLitTimestampNs = frame.timestampNs,
            hasPedestal = hasPedestal,
            pedestalContrast = if (hasPedestal) preExcess else 0f,
        )
        model.slotPcbBg[0] = perpBg
        model.recomputeSlotCoords()
        slotLit.fill(false)
        slotLit[0] = true
        return model
    }

    private fun buildMultiLaneModelFromDiscovery(
        laneCount: Int,
        frame: LuminanceFrame,
    ): StripModel? {
        if (!hasFreshHighDiff(frame.timestampNs) || laneCount < 2) return null
        val step = gridStep
        val size = gridW * gridH
        val threshold = max(MIN_MOD_SPAN, lastHighDiffMax * 0.35f)

        val components = extractBrightComponents(lastHighDiffGrid, threshold, maxBlobCells = max(24, size / 8))
        matchDiscoveryMultiLanePeaks(components, laneCount, step, frame)?.let { return it }

        val rawPeaks = extractLocalMaximaPeaks(lastHighDiffGrid, threshold)
        matchDiscoveryMultiLanePeaks(rawPeaks, laneCount, step, frame)?.let { return it }

        return findBloomedBarStrip(
            threshold = threshold,
            step = step,
            frame = frame,
            slotCount = laneCount,
            grid = lastHighDiffGrid,
            fromDiscovery = true,
        )
    }

    private fun buildAutoMultiLaneModelFromDiscovery(frame: LuminanceFrame): StripModel? {
        if (!hasFreshHighDiff(frame.timestampNs)) return null
        val step = gridStep
        val size = gridW * gridH
        val threshold = max(MIN_MOD_SPAN, lastHighDiffMax * 0.35f)
        val searchCounts = activeSearchCounts()

        val components = extractBrightComponents(lastHighDiffGrid, threshold, maxBlobCells = max(24, size / 8))
        findStripAcrossCounts(components, searchCounts, step, frame, fromDiscovery = true)?.let { return it }
        for (target in COALESCED_AUTO_COUNTS) {
            if (components.size > target) {
                findCoalescedNBlobStrip(components, target, step, frame, fromDiscovery = true)?.let { return it }
            }
        }

        val rawPeaks = extractLocalMaximaPeaks(lastHighDiffGrid, threshold)
        findStripAcrossCounts(rawPeaks, searchCounts, step, frame, fromDiscovery = true)?.let { return it }
        for (target in COALESCED_AUTO_COUNTS) {
            if (rawPeaks.size > target) {
                findCoalescedNBlobStrip(rawPeaks, target, step, frame, fromDiscovery = true)?.let { return it }
            }
        }
        return null
    }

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

        // 2. Exact N peaks (e.g. 2 LEDs, 4 LEDs, 8 LEDs).
        findNPeakStrip(
            peaks = peaks,
            slotCount = laneCount,
            step = step,
            frame = frame,
            fromDiscovery = true,
        )?.let { return it }

        // 3. Exact integer multiples k * N for GapLeds=0 grouped lanes (e.g. 4 LEDs = 2x2 lanes).
        for (k in 2..4) {
            val totalSlots = laneCount * k
            if (totalSlots > MAX_SLOT_COUNT || peaks.size < totalSlots) break
            findNPeakStrip(
                peaks = peaks,
                slotCount = totalSlots,
                step = step,
                frame = frame,
                fromDiscovery = true,
            )?.let { return it }
        }
        return null
    }

    private fun sampleHighDiffAt(ux: Float, uy: Float): Float {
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

    private fun sampleModSpanAt(ux: Float, uy: Float): Float {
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

    private fun sampleModMinAt(ux: Float, uy: Float): Float {
        if (gridW <= 0 || gridH <= 0 || modMinGrid.isEmpty()) return 0f
        val gx = (ux / gridStep).toInt().coerceIn(0, gridW - 1)
        val gy = (uy / gridStep).toInt().coerceIn(0, gridH - 1)
        return modMinGrid[gy * gridW + gx]
    }

    private fun sampleModMinPerp(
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

    private fun activeSearchCounts(): IntArray {
        val target = expectedLaneCount
        return if (target != null && target >= 2) intArrayOf(target) else AUTO_SEARCH_COUNTS
    }

    private fun searchForStrip(frame: LuminanceFrame): StripModel? {
        if (lastModTimestampNs != frame.timestampNs) {
            updateModulationGrid(frame)
        }
        ensureGridBuffers(frame.uprightWidth, frame.uprightHeight)

        val step = gridStep
        val w = gridW
        val h = gridH
        val size = w * h

        if (bgFramesInitialized == 0) {
            for (i in 0 until size) {
                bgGrid[i] = rawGrid[i]
                diffGrid[i] = 0f
            }
            bgFramesInitialized = 1
            // Never lock on static frame 0; only allow immediate acquisition if a localized
            // flicker was already confirmed in the persistent modulation grid (e.g. after evicting
            // a stale static lock in favor of an actively flickering lamp elsewhere).
            return acquireConfirmedLocalizedFlicker(frame)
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

        // If 1-lane monochrome mode is already expected, acquire directly onto the flickering
        // source as a 1-slot cutout instead of provisionally locking onto a multi-LED subset.
        if (expectedLaneCount == 1) {
            return acquireConfirmedLocalizedFlicker(frame)
        }

        val searchCounts = activeSearchCounts()
        val multiLaneTarget = expectedLaneCount?.takeIf { it >= 2 }
        val minBrightPixels = multiLaneTarget ?: DEFAULT_SLOT_COUNT

        // Path 1 (Fast 1-frame temporal-diff flash lock): handles both OFF->HIGH and LOW->HIGH
        // global discovery pulses. Rejects whole-scene shifts (> 34%) and motion wakes while
        // still accepting close-up wide square-tile strips.
        val validFlashFrame = maxDiff >= MIN_FLASH_DIFF &&
            brightPixelCount in minBrightPixels..(size * 0.34f).toInt() &&
            !(negDiffPixelCount >= 8 && negDiffPixelCount > (brightPixelCount * 0.35f).toInt())

        if (validFlashFrame) {
            val compThreshold = max(MIN_FLASH_DIFF, maxDiff * 0.38f)
            val components = extractBrightComponents(diffGrid, compThreshold, maxBlobCells = max(24, size / 8))

            var candidate = matchFlashCandidates(components, searchCounts, step, frame)

            if (candidate == null) {
                val peakThreshold = max(MIN_FLASH_DIFF, maxDiff * 0.38f)
                val rawPeaks = extractLocalMaximaPeaks(diffGrid, peakThreshold)
                candidate = matchFlashCandidates(rawPeaks, searchCounts, step, frame)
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
        return acquireConfirmedLocalizedFlicker(frame)
    }

    private fun acquireConfirmedLocalizedFlicker(frame: LuminanceFrame): StripModel? {
        if (localizedFlickerEdges < MIN_FLICKER_EDGES_TO_LOCK || !hasFreshHighDiff(frame.timestampNs)) {
            return null
        }
        val explicitMulti = expectedLaneCount?.takeIf { it >= 2 }
        if (explicitMulti != null) {
            return buildMultiLaneModelFromDiscovery(explicitMulti, frame)
        }
        if (expectedLaneCount == 1) {
            return buildSingleLaneModelFromDiscovery(frame)
        }
        return buildAutoMultiLaneModelFromDiscovery(frame)
            ?: buildSingleLaneModelFromDiscovery(frame)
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
    ): StripModel? {
        val explicitTarget = expectedLaneCount?.takeIf { it >= 2 }
        if (explicitTarget != null) {
            // Prefer coalescing multi-LED groups (e.g. 4 LEDs as 2 pairs -> 2 lanes) BEFORE
            // raw 2-peak matching so we never lock onto 2 LEDs belonging to the same lane.
            if (peaks.size > explicitTarget) {
                val coalesced = findCoalescedNBlobStrip(
                    peaks = peaks,
                    targetSlotCount = explicitTarget,
                    step = step,
                    frame = frame,
                )
                if (coalesced != null) return coalesced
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

    /**
     * Extracts connected bright components from [grid] above [threshold], computing each
     * component's intensity-weighted centroid `(cx, cy)` and peak contrast. Rejects oversized
     * glare/surface patches (`count > maxBlobCells`).
     */
    private fun extractBrightComponents(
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

    private fun extractLocalMaximaPeaks(grid: FloatArray, threshold: Float): List<Peak> {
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

    private fun findNPeakStrip(
        peaks: List<Peak>,
        slotCount: Int,
        step: Int,
        frame: LuminanceFrame,
        fromDiscovery: Boolean = false,
    ): StripModel? {
        if (peaks.size < slotCount) return null

        val minLenGrid = if (slotCount == 2) {
            max(4f, min(gridW, gridH) * 0.04f)
        } else {
            max(8f, min(gridW, gridH) * 0.08f)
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
                    val score = scoreNPointWindow(window, slotCount, minLenGrid) ?: continue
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
                    val score = scoreNPointWindow(window, slotCount, minLenGrid) ?: continue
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
            buildModelFromDiscoveryCoords(frame, coarseX, coarseY)
        } else {
            refineAndBuildModel(frame, coarseX, coarseY)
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
            max(8f, min(gridW, gridH) * 0.07f)
        } else {
            max(10f, min(gridW, gridH) * 0.10f)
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

                val coalesced = coalesceClosePairs(onLine, targetSlotCount) ?: continue
                if (coalesced.peaks.size < targetSlotCount) continue

                for (start in 0..(coalesced.peaks.size - targetSlotCount)) {
                    val window = coalesced.peaks.subList(start, start + targetSlotCount)
                    if (targetSlotCount == 2) {
                        val c0 = coalesced.counts[start]
                        val c1 = coalesced.counts[start + 1]
                        if (c0 < 2 || c1 < 2 || abs(c0 - c1) > 1) continue
                    }
                    val score = scoreNPointWindow(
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
            buildModelFromDiscoveryCoords(frame, coarseX, coarseY)
        } else {
            refineAndBuildModel(frame, coarseX, coarseY)
        }
    }

    private data class CoalescedChain(
        val peaks: List<Pair<Float, Peak>>,
        val counts: List<Int>,
    )

    /**
     * Iteratively merges adjacent collinear peaks whose gap is clearly smaller than their
     * immediate neighboring gap(s) (`ratio < 0.72`, perspective-invariant), stopping when no
     * close pair remains or [targetSlotCount] blobs are reached.
     */
    private fun coalesceClosePairs(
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

        return if (work.size >= targetSlotCount) CoalescedChain(work, mergedCount) else null
    }

    private fun scoreNPointWindow(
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

    private fun findBloomedBarStrip(
        threshold: Float,
        step: Int,
        frame: LuminanceFrame,
        slotCount: Int = DEFAULT_SLOT_COUNT,
        grid: FloatArray = diffGrid,
        fromDiscovery: Boolean = false,
    ): StripModel? {
        val w = gridW
        val h = gridH
        val size = w * h
        visitedGrid.fill(false)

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
            if (visitedGrid[startIdx] || grid[startIdx] < threshold) continue

            // BFS connected component
            var head = 0
            var tail = 0
            bfsQueue[tail++] = startIdx
            visitedGrid[startIdx] = true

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
                val wt = grid[cur]
                count++
                wSum += wt
                meanX += cx * wt
                meanY += cy * wt
                sumXX += cx * cx * wt
                sumYY += cy * cy * wt
                sumXY += cx * cy * wt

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
                if (grid[gy * w + gx] >= minSlotDiff) {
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
            buildModelFromDiscoveryCoords(frame, coarseX, coarseY)
        } else {
            refineAndBuildModel(frame, coarseX, coarseY)
        }
        return model?.apply {
            isDiffusedBar = true
            interSlotValleyRatio = max(interSlotValleyRatio, measureGridInterSlotValleyRatio(this, grid))
        }
    }

    /**
     * Builds a locked multi-lane [StripModel] directly from CRC-validated discovery modulation
     * peaks (`lastHighDiffGrid`), refining against [frame] when the LEDs happen to be visible
     * right now but still locking immediately even if [frame] is already dim/dark at the start
     * of the 100 ms LOW handover!
     */
    private fun buildModelFromDiscoveryCoords(
        frame: LuminanceFrame,
        coarseX: FloatArray,
        coarseY: FloatArray,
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
            val perpBg = sampleModMinPerp(coarseX[i], coarseY[i], initPerpX, initPerpY, initPitch)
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
            )
            if (measured.contrast >= MIN_PEDESTAL_SLOT_CONTRAST) {
                refX[i] = measured.cx
                refY[i] = measured.cy
            } else {
                refX[i] = coarseX[i]
                refY[i] = coarseY[i]
            }
            peakSum += max(sampleHighDiffAt(refX[i], refY[i]), measured.contrast)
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
        slotLit.fill(false)

        var pedCount = 0
        var pedSum = 0f
        for (i in 0 until slotCount) {
            slotLit[i] = true
            model.slotPcbBg[i] = slotBgs[i]
            val slotMin = sampleModMinAt(model.slotX[i], model.slotY[i])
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
    private fun refineAndBuildModel(
        frame: LuminanceFrame,
        coarseX: FloatArray,
        coarseY: FloatArray,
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
        val refineModGate = if (modInitialized && lastModTimestampNs == frame.timestampNs) {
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
            val pcbBg = samplePreFlashGapBg(coarseX, coarseY, i, slotCount)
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
        slotLit.fill(false)
        for (i in 0 until slotCount) {
            slotLit[i] = true
        }

        var prePedestalCount = 0
        var prePedestalSum = 0f
        for (i in 0 until slotCount) {
            val preSlot = samplePreFlashBg(model.slotX[i], model.slotY[i])
            val preGap = samplePreFlashGapBg(model.slotX, model.slotY, i, slotCount)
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

    // ------------------------------------------------------------------------
    // LOCKED: Pure 60fps Visual Cutout Tracking + Fast Shift Recovery (Zero Gyro Lag)
    // ------------------------------------------------------------------------

    private fun trackLockedStrip(frame: LuminanceFrame, model: StripModel): Boolean {
        val uw = frame.uprightWidth.toFloat()
        val uh = frame.uprightHeight.toFloat()
        val slotCount = model.slotCount
        val lastSlot = model.lastSlot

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
        val searchRadius = if (slotCount == 1) {
            max(model.pitchPx * 0.80f, 16f).coerceIn(10f, 48f)
        } else {
            (model.pitchPx * 0.42f).coerceIn(3f, 48f)
        }
        val litThreshold = if (model.hasPedestal) {
            max(
                MIN_PEDESTAL_TRACK_CONTRAST,
                min(model.pedestalContrast * 0.48f, model.peakContrast * 0.16f),
            )
        } else {
            max(18f, model.peakContrast * 0.16f)
        }

        val modGridFresh = modInitialized && lastModTimestampNs == frame.timestampNs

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
                val perpBg = samplePerpendicularBackground(frame, px, py, perpX, perpY, model.pitchPx)
                val bg = max(perpBg, model.slotPcbBg[i])
                val slotMinModSpan = if (modGridFresh) {
                    val localMod = sampleModSpanAt(px, py)
                    if (localMod >= MIN_MOD_SPAN * 0.45f || (slotCount == 1 && hasFreshHighDiff(frame.timestampNs))) {
                        MIN_MOD_SPAN * 0.40f
                    } else {
                        0f
                    }
                } else {
                    0f
                }
                val meas = measureLocalCentroid(
                    frame = frame,
                    predX = px,
                    predY = py,
                    searchRadiusPx = searchRadius,
                    localBg = bg,
                    axisDirX = if (slotCount == 1) 0f else model.dirX,
                    axisDirY = if (slotCount == 1) 0f else model.dirY,
                    minModSpan = slotMinModSpan,
                )
                slotContrast[i] = meas.contrast
                if (meas.contrast >= litThreshold) {
                    slotLit[i] = true
                    slotMeasX[i] = meas.cx
                    slotMeasY[i] = meas.cy
                    litCount++
                    litContrastSum += meas.contrast
                    if (meas.contrast < minLitContrast) minLitContrast = meas.contrast
                    if (meas.contrast > maxLitContrast) maxLitContrast = meas.contrast
                } else {
                    slotLit[i] = false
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
            val minMatchesRequired = if (litCount > 0) {
                max(litCount + 1, if (discoveryPartialDrop) slotCount else min(2, slotCount))
            } else if (discoveryListening && slotCount >= 2) {
                max(min(2, slotCount), (slotCount * 3 + 3) / 4)
            } else {
                0
            }
            val recovered = tryVisualCutoutRecenter(
                frame = frame,
                model = model,
                perpX = perpX,
                perpY = perpY,
                litThreshold = litThreshold,
                minMatchesOverride = minMatchesRequired,
                allowPartialAlongShift = litCount == 0,
            )
            if (recovered) {
                model.consecutivePartialDiscoveryFrames = 0
                measureAllSlots()
            }
        }

        // Step 2b: Instant ±1*pitch off-by-one slip recovery when an end slot is dark while other
        // slot(s) are lit (e.g., 2-lane lock shifted onto [empty, LED 0] instead of [LED 0, LED 1]).
        // Strictly requires the shifted alignment to yield MORE lit modulating slots so neither
        // legitimate partial payload frames nor nearby static bright lights can trigger a shift.
        if (slotCount >= 2 && litCount in 1 until slotCount && (!slotLit[0] || !slotLit[lastSlot])) {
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
        for (i in 0 until slotCount) {
            val curC = slotContrast[i]
            if (curC < MIN_PEDESTAL_TRACK_CONTRAST * 0.5f) {
                hasCleanDarkSlot = true
            }
            if (!model.slotBaselineInitialized) {
                model.slotBaseline[i] = curC
            } else {
                if (abs(curC - model.slotBaseline[i]) >= MIN_LOCK_MOD_DELTA) {
                    slotModulatedThisFrame = true
                    model.slotLastModulatedNs[i] = frame.timestampNs
                }
                model.slotBaseline[i] += (curC - model.slotBaseline[i]) * envAlpha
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
            return darkDurationNs <= LOCK_DARK_TIMEOUT_NS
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
                    val gPerpBg = samplePerpendicularBackground(frame, mx, my, perpX, perpY, model.pitchPx)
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
            if (!slotLit[i]) continue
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
                if (!slotLit[i]) continue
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
                if (!slotLit[i]) continue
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
                if (!slotLit[i]) continue
                if (slotContrast[i] < diffusedMinFitContrast) continue
                sumDx += slotMeasX[i] - model.slotX[i]
                sumDy += slotMeasY[i] - model.slotY[i]
            }
            val maxShift = model.pitchPx * 0.40f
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
                model.centerX += tx * 0.55f
                model.centerY += ty * 0.55f
            }
        }

        model.recomputeSlotCoords()
        return true
    }

    // ------------------------------------------------------------------------
    // Cutout Quad & Viewport Region Projection
    // ------------------------------------------------------------------------

    private fun buildLockedResult(
        frame: LuminanceFrame,
        model: StripModel,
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

        val targetLanes = expectedLaneCount
        val logicalLaneCount = when {
            slotCount == 1 || targetLanes == 1 -> 1
            targetLanes != null && slotCount > targetLanes && slotCount % targetLanes == 0 -> targetLanes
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
        val padAlong = if (slotCount == 1) max(model.pitchPx.coerceAtMost(24f) * 0.70f, 10f) else model.pitchPx * 0.90f
        val padPerp = if (slotCount == 1) max(model.pitchPx * 0.92f, 12f) else model.pitchPx * 1.10f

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
            if (slotLit[i]) litCount++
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
     * Estimates the average inter-slot midpoint-to-peak contrast ratio on a downsampled diff [grid]
     * (`0f` = crisp separated bare LEDs, `> 0.35f` = diffused continuous bar with optical overlap).
     */
    private fun measureGridInterSlotValleyRatio(model: StripModel, grid: FloatArray): Float {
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

    private fun sampleGridAtUpright(grid: FloatArray, ux: Float, uy: Float): Float {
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
            if (sign == 1 && slotLit[0]) continue
            if (sign == -1 && slotLit[lastSlot]) continue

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
                val perpBg = samplePerpendicularBackground(frame, sx, sy, perpX, perpY, model.pitchPx)
                val c = v - max(perpBg, model.slotPcbBg[i])
                if (c >= litThreshold) {
                    val modOk = !modGridFresh || sampleModSpanAt(sx, sy) >= slipModThreshold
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
     * Fast visual cutout shift recovery when the user moves the phone faster than [searchRadius]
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
        val modGridFresh = modInitialized && lastModTimestampNs == frame.timestampNs
        val requireMod = modGridFresh && (slotCount == 1 || hasFreshHighDiff(frame.timestampNs))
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
                    val modSpan = if (modGridFresh) sampleModSpanAt(sx, sy) else 0f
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
                    val perpBg = samplePerpendicularBackground(frame, sx, sy, perpX, perpY, model.pitchPx)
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

    private fun samplePreFlashBg(ux: Float, uy: Float): Float {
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
    private fun samplePreFlashGapBg(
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

    // ------------------------------------------------------------------------
    // Math Helpers: Local Centroid, Perpendicular Background & 1D Projective Fit
    // ------------------------------------------------------------------------

    private data class CentroidMeasurement(
        val cx: Float,
        val cy: Float,
        val contrast: Float,
    )

    private fun samplePerpendicularBackground(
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
    private fun measureLocalCentroid(
        frame: LuminanceFrame,
        predX: Float,
        predY: Float,
        searchRadiusPx: Float,
        localBg: Float,
        axisDirX: Float = 0f,
        axisDirY: Float = 0f,
        minModSpan: Float = 0f,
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
                if (minModSpan > 0f && sampleModSpanAt(px.toFloat(), py.toFloat()) < minModSpan) {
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
                if (minModSpan > 0f && sampleModSpanAt(px.toFloat(), py.toFloat()) < minModSpan) {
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

    private data class ProjectiveFit1D(
        val p0: Float,
        val p1: Float,
        val c: Float,
        val rmsError: Float,
    )

    /**
     * Closed-form 3x3 linear least-squares fit of the 1D perspective model:
     * `u(s) = (p0 + p1 * s) / (1 + c * s)` for `s_i = (2 * i - (N - 1)) / (N - 1)` in `[-1, 1]`.
     * For `N == 2`, returns the exact linear fit (`c = 0`).
     */
    private fun fit1DProjective(u: FloatArray): ProjectiveFit1D? {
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

    companion object {
        private const val DEFAULT_SLOT_COUNT = 4
        private const val MAX_SLOT_COUNT = 64
        private val SUPPORTED_STRIP_COUNTS = intArrayOf(64, 32, 16, 8, 4, 2, 1)
        private val AUTO_SEARCH_COUNTS = intArrayOf(64, 32, 16, 8, 4)
        private val COALESCED_AUTO_COUNTS = intArrayOf(16, 8, 4, 2)
        private const val MIN_FLASH_DIFF = 34f
        private const val MIN_MOD_SPAN = 22f
        private const val MOD_ENVELOPE_TAU_MS = 420f
        private const val MOD_IDLE_RESET_NS = 300_000_000L
        private const val HIGH_DIFF_FRESHNESS_NS = 650_000_000L
        private const val LOCALIZED_FLICKER_RESET_NS = 700_000_000L
        private const val MIN_FLICKER_EDGES_TO_LOCK = 3
        private const val SLOT_BASELINE_TAU_MS = 250f
        private const val MIN_LOCK_MOD_DELTA = 14f
        private const val STATIC_LOCK_YIELD_TO_FLICKER_NS = 350_000_000L
        private const val DEAD_SLOT_EVICT_NS = 450_000_000L
        private const val STATIC_LOCK_IDLE_TIMEOUT_NS = 2_500_000_000L
        private const val MIN_LOCK_SLOT_CONTRAST = 30f
        private const val MIN_PEDESTAL_SLOT_CONTRAST = 20f
        private const val MIN_PEDESTAL_TRACK_CONTRAST = 16f
        private const val MIN_BLOOMED_BAR_DIFF = 42f
        private const val DIFFUSED_BAR_VALLEY_THRESHOLD = 0.38f
        private const val MIN_UNIFORMITY_RATIO = 0.38f
        private const val MAX_CANDIDATE_PEAKS = 80
        private const val MAX_PERSPECTIVE_C = 0.42f
        private const val SCALE_DEADBAND = 0.022f
        private const val LOCK_DARK_TIMEOUT_NS = 1_400_000_000L
        private const val BLACK_OFF_PEDESTAL_SUPPRESS_NS = 1_500_000_000L
        private val VALLEY_PROBE_FRACS = floatArrayOf(0.38f, 0.41f, 0.44f, 0.47f, 0.50f, 0.53f, 0.56f, 0.59f, 0.62f)
    }
}
