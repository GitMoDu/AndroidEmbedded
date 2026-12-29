package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision

import com.dogecoding.android_embedded.inertia.components.smoke_signals.ReceiverStatus
import com.dogecoding.android_embedded.inertia.components.smoke_signals.ScannerEventKind
import com.dogecoding.android_embedded.inertia.components.smoke_signals.ScannerNotificationEvent
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.DiscoveryProtocol
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.DiscoveryStage
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.FourBFiveB
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.OpticalProfile
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.OpticalProtocol
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.OpticalReceiverPipeline
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

@RunWith(JUnit4::class)
class OpticalStripTrackerTest {

    private val goldenPayload: ByteArray = intArrayOf(
        0x02, 0x01, 0x78, 0x56, 0x34, 0x12,
        0x01, 0x02, 0x07, 0x00, 0x04, 0x01, 0x04, 0x00,
        'H'.code, 'a'.code, 'l'.code, 'l'.code, 'E'.code,
        0x00, 0xAA, 0x55, 0xFF,
    ).map { it.toByte() }.toByteArray()

    private val goldenBurst: ByteArray = OpticalProtocol.encodeFrameBytes(goldenPayload)

    private fun feedParallelBurstFrames(
        startTs: Long,
        framePeriodNs: Long,
        laneCount: Int = 4,
        payloadBytes: ByteArray = goldenBurst,
        reversed: Boolean = false,
        renderAllSlots: (BooleanArray) -> Unit,
    ): Long {
        val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
        val profile = OpticalProfile.fromLaneCount(laneCount)!!
        val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(profile)
        val payLanes = FourBFiveB.encodeParallelLevels(
            payloadBytes,
            streamCount = laneCount,
        )
        var ts = startTs
        val discStart = ts
        val discEnd = discStart + discLevels.size * cellNs
        val payStart = discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
        val payEnd = payStart + payLanes[0].size * cellNs
        val endNs = payEnd + DiscoveryProtocol.TRAILING_PAUSE_NS

        while (ts <= endNs) {
            val highs = when {
                ts < discEnd -> {
                    val idx = ((ts - discStart) / cellNs).toInt()
                        .coerceIn(0, discLevels.lastIndex)
                    BooleanArray(laneCount) { discLevels[idx] }
                }
                ts < payStart -> BooleanArray(laneCount) { false }
                ts < payEnd -> {
                    val cellIdx = ((ts - payStart) / cellNs).toInt()
                        .coerceIn(0, payLanes[0].lastIndex)
                    BooleanArray(laneCount) { slot ->
                        val logical = if (reversed) laneCount - 1 - slot else slot
                        payLanes[logical][cellIdx]
                    }
                }
                else -> BooleanArray(laneCount) { false }
            }
            renderAllSlots(highs)
            ts += framePeriodNs
        }
        return ts
    }

    private fun feedFourLaneBurstFrames(
        startTs: Long,
        framePeriodNs: Long,
        payloadBytes: ByteArray = goldenBurst,
        reversed: Boolean = false,
        renderAllSlots: (BooleanArray) -> Unit,
    ): Long = feedParallelBurstFrames(
        startTs = startTs,
        framePeriodNs = framePeriodNs,
        laneCount = 4,
        payloadBytes = payloadBytes,
        reversed = reversed,
        renderAllSlots = renderAllSlots,
    )

    @Test
    fun tracker_tiltedForeshortenedFourLedStripWithRoomClutter_locksOnDiscoveryAndDecodesGoldenPacket() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        var aeLockedSeen = false
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onExposureLockRequested = { locked -> if (locked) aeLockedSeen = true },
        )

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        val baseScene = buildClutteredRoomScene(w, h, bgValue = 22)
        val angleRad = (22.0 * PI / 180.0).toFloat()
        val perspectiveC = 0.22f

        var everLocked = false
        var measuredPerspC = 0f

        fun renderAndFeed(slotHighs: BooleanArray) {
            val yPlane = baseScene.copyOf()
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = 185f,
                centerY = 235f,
                angleRad = angleRad,
                halfLengthPx = 60f, // 4 LEDs = 3 pitches * 40px
                perspectiveC = perspectiveC,
                slotHighs = slotHighs,
                ledRadiusPx = 4.5f,
                ledBoost = FloatArray(4) { 175f },
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                    viewportWidth = 1080,
                    viewportHeight = 1440,
                ),
            )
            if (pipeline.state.value.trackingStatus == TrackingStatus.LOCKED) {
                everLocked = true
                measuredPerspC = pipeline.state.value.debug.perspectiveC
            }
            ts += framePeriodNs
        }

        // 1. Dark idle frames (all 4 LEDs OFF) — tracker must NOT false-lock on bright static room clutter!
        repeat(6) { renderAndFeed(BooleanArray(4) { false }) }
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)

        // 2. Mandatory Compact Discovery v4 (0x44, 44 B0 E9) + 100 ms handover + 4-lane golden burst
        feedFourLaneBurstFrames(ts, framePeriodNs, goldenBurst, reversed = false, renderAllSlots = ::renderAndFeed)

        assertThat(everLocked).isTrue()
        assertThat(aeLockedSeen).isTrue()
        assertThat(abs(measuredPerspC - perspectiveC)).isLessThan(0.10f)

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_4)
        assertThat(state.debug.forwardLane.groupsDecoded).isEqualTo(13L)
        val dump = state.lastCapturedPacket!!
        assertThat(dump.payloadBytes).isEqualTo(goldenPayload)
        assertThat(dump.linkCrcValid).isTrue()
    }

    @Test
    fun tracker_handheldDriftRotationAndScale_tracksAcrossAllDarkCellsAndDecodes() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        var curCx = 165f
        var curCy = 250f
        var curAngle = (-10.0 * PI / 180.0).toFloat()
        var curHalfLen = 58f
        var driftActive = false

        fun renderStep(slotHighs: BooleanArray) {
            if (driftActive) {
                curCx += 0.25f
                curCy -= 0.18f
                curAngle += 0.0009f
                curHalfLen *= 1.0004f
            }

            val yPlane = ByteArray(w * h) { 18 }
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = curCx,
                centerY = curCy,
                angleRad = curAngle,
                halfLengthPx = curHalfLen,
                perspectiveC = 0.08f,
                slotHighs = slotHighs,
                ledRadiusPx = 4.2f,
                ledBoost = FloatArray(4) { 190f },
            )

            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            if (pipeline.state.value.trackingStatus == TrackingStatus.LOCKED) {
                driftActive = true
            }
            ts += framePeriodNs
        }

        repeat(5) { renderStep(BooleanArray(4) { false }) }
        feedFourLaneBurstFrames(ts, framePeriodNs, goldenBurst, reversed = false, renderAllSlots = ::renderStep)

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun adaptiveBrightness_brightBackgroundAndPerLedVignetting_decodesWithoutManualTuning() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        val brightRoomBg = 135
        val vignettedBoosts = floatArrayOf(58f, 95f, 95f, 58f)

        fun renderAndFeed(slotHighs: BooleanArray) {
            val yPlane = ByteArray(w * h) { brightRoomBg.toByte() }
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = 180f,
                centerY = 240f,
                angleRad = 0.05f,
                halfLengthPx = 66f,
                perspectiveC = 0f,
                slotHighs = slotHighs,
                ledRadiusPx = 4.5f,
                ledBoost = vignettedBoosts,
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            ts += framePeriodNs
        }

        repeat(5) { renderAndFeed(BooleanArray(4) { false }) }
        feedFourLaneBurstFrames(ts, framePeriodNs, goldenBurst, reversed = false, renderAllSlots = ::renderAndFeed)

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.debug.adaptive.calibrated).isTrue()
        assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun tracker_reversedTiltedFourLedStripInAutoMode_locksAndDecodesReversed() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        fun renderAndFeed(slotHighs: BooleanArray) {
            val yPlane = ByteArray(w * h) { 15 }
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = 175f,
                centerY = 250f,
                angleRad = (-18.0 * PI / 180.0).toFloat(),
                halfLengthPx = 60f,
                perspectiveC = -0.15f,
                slotHighs = slotHighs,
                ledRadiusPx = 4.5f,
                ledBoost = FloatArray(4) { 185f },
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            ts += framePeriodNs
        }

        repeat(5) { renderAndFeed(BooleanArray(4) { false }) }
        feedFourLaneBurstFrames(ts, framePeriodNs, goldenBurst, reversed = true, renderAllSlots = ::renderAndFeed)

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_4)
        assertThat(state.activeDirection).isEqualTo(DetectedBitDirection.REVERSED)
        assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun tracker_sustainedAllOnBloomedFourLedStrip_doesNotShrinkOverTime() {
        val tracker = OpticalStripTracker()
        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        val trueHalfLen = 54f // 3 pitches * 36 px = 108 px
        val truePitch = (2f * trueHalfLen) / 3f

        fun makeFrame(allOn: Boolean): LuminanceFrame {
            val yPlane = ByteArray(w * h) { 20 }
            if (allOn) {
                paint1DStrip(
                    buffer = yPlane,
                    width = w,
                    height = h,
                    centerX = 180f,
                    centerY = 240f,
                    angleRad = 0.04f,
                    halfLengthPx = trueHalfLen,
                    perspectiveC = 0f,
                    slotHighs = BooleanArray(4) { true },
                    ledRadiusPx = 14f,
                    ledBoost = FloatArray(4) { 210f },
                )
            }
            val f = LuminanceFrame(
                width = w,
                height = h,
                rowStride = w,
                pixelStride = 1,
                rotationDegrees = 0,
                timestampNs = ts,
                yPlane = yPlane,
            )
            ts += framePeriodNs
            return f
        }

        repeat(4) { tracker.detect(makeFrame(allOn = false)) }
        val lockResult = tracker.detect(makeFrame(allOn = true))
        assertThat(lockResult).isInstanceOf(BlobDetectionResult.Locked::class.java)
        val initialPitch = (lockResult as BlobDetectionResult.Locked).pitchUprightPx
        assertThat(initialPitch).isWithin(3.5f).of(truePitch)

        var lastResult: BlobDetectionResult.Locked = lockResult
        repeat(60) {
            val res = tracker.detect(makeFrame(allOn = true))
            assertThat(res).isInstanceOf(BlobDetectionResult.Locked::class.java)
            lastResult = res as BlobDetectionResult.Locked
        }

        val finalPitch = lastResult.pitchUprightPx
        assertThat(finalPitch).isWithin(initialPitch * 0.06f).of(initialPitch)
    }

    @Test
    fun tracker_whitePcbStripOnBlackDesk_ignoresShakeAndDecodesLowBrightnessBurst() = runBlocking {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )
        val emitted = mutableListOf<ScannerNotificationEvent>()
        val collectJob = launch(Dispatchers.Unconfined) {
            pipeline.events.collect { emitted.add(it) }
        }

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        fun renderWhitePcbFrame(
            centerX: Float,
            centerY: Float,
            slotHighs: BooleanArray,
        ) {
            val yPlane = ByteArray(w * h) { 8 }
            val pcbX0 = (centerX - 80f).toInt().coerceAtLeast(0)
            val pcbX1 = (centerX + 180f).toInt().coerceAtMost(w - 1)
            val pcbY0 = (centerY - 9f).toInt().coerceAtLeast(0)
            val pcbY1 = (centerY + 9f).toInt().coerceAtMost(h - 1)
            for (y in pcbY0..pcbY1) {
                val row = y * w
                for (x in pcbX0..pcbX1) {
                    yPlane[row + x] = 140.toByte()
                }
            }
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = centerX,
                centerY = centerY,
                angleRad = 0f,
                halfLengthPx = 54f,
                perspectiveC = 0f,
                slotHighs = slotHighs,
                ledRadiusPx = 4.5f,
                ledBoost = FloatArray(4) { 75f },
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            ts += framePeriodNs
        }

        repeat(6) { renderWhitePcbFrame(160f, 240f, BooleanArray(4) { false }) }
        renderWhitePcbFrame(168f, 246f, BooleanArray(4) { false })
        renderWhitePcbFrame(156f, 236f, BooleanArray(4) { false })
        renderWhitePcbFrame(160f, 240f, BooleanArray(4) { false })
        repeat(5) { renderWhitePcbFrame(160f, 240f, BooleanArray(4) { false }) }

        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)
        assertThat(pipeline.state.value.clockTicksObserved).isEqualTo(0L)

        feedFourLaneBurstFrames(ts, framePeriodNs, goldenBurst) { highs ->
            renderWhitePcbFrame(160f, 240f, highs)
        }

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayload)
        assertThat(emitted.any { it.kind == ScannerEventKind.PACKET_READ_OK }).isTrue()
        collectJob.cancel()
    }

    @Test
    fun pipeline_trackingLostAndCrcFailure_emitNotificationEvents() = runBlocking {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )
        val emitted = mutableListOf<ScannerNotificationEvent>()
        val collectJob = launch(Dispatchers.Unconfined) {
            pipeline.events.collect { emitted.add(it) }
        }

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        fun feed(slotHighs: BooleanArray) {
            val yPlane = ByteArray(w * h) { 15 }
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = 180f,
                centerY = 240f,
                angleRad = 0f,
                halfLengthPx = 54f,
                perspectiveC = 0f,
                slotHighs = slotHighs,
                ledRadiusPx = 4.5f,
                ledBoost = FloatArray(4) { 185f },
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            ts += framePeriodNs
        }

        repeat(5) { feed(BooleanArray(4) { false }) }

        val badBurst = goldenBurst.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        ts = feedFourLaneBurstFrames(ts, framePeriodNs, badBurst, reversed = false, renderAllSlots = ::feed)
        assertThat(emitted.any { it.kind == ScannerEventKind.CRC_FAILED }).isTrue()

        // Go completely dark for > 1.4s -> tracker must drop lock and emit TRACKING_LOST!
        repeat(95) { feed(BooleanArray(4) { false }) }
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)
        assertThat(emitted.any { it.kind == ScannerEventKind.TRACKING_LOST }).isTrue()

        collectJob.cancel()
    }

    @Test
    fun tracker_ignoresPartialLanesAndOnlyLocksOnFullFourLedFlash() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L
        val trueHalfLen = 54f // true pitch = 36 px

        var lockedPitch = 0f

        fun feed(slotHighs: BooleanArray) {
            val yPlane = ByteArray(w * h) { 18 }
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = 180f,
                centerY = 240f,
                angleRad = 0.02f,
                halfLengthPx = trueHalfLen,
                perspectiveC = 0f,
                slotHighs = slotHighs,
                ledRadiusPx = 7.5f,
                ledBoost = FloatArray(4) { 185f },
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            if (pipeline.state.value.trackingStatus == TrackingStatus.LOCKED && lockedPitch == 0f) {
                lockedPitch = pipeline.state.value.debug.stripPitchPx
            }
            ts += framePeriodNs
        }

        // Partial lane states (2 or 3 LEDs) MUST be rejected during acquisition!
        repeat(5) { feed(BooleanArray(4) { false }) }
        repeat(2) { feed(booleanArrayOf(true, false, true, false)) }
        repeat(2) { feed(booleanArrayOf(true, true, false, true)) }
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)

        // Dark pause -> Discovery v4 (all 4 LEDs pulse ON/OFF) + golden burst
        repeat(5) { feed(BooleanArray(4) { false }) }
        feedFourLaneBurstFrames(ts, framePeriodNs, goldenBurst, reversed = false, renderAllSlots = ::feed)

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(lockedPitch).isWithin(3.0f).of(36f)
        assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun tracker_fastHandheldJumpAcrossDarkFrame_recoversWithoutGyro() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        var cx = 180f
        var cy = 220f
        var frameCount = 0

        fun feed(slotHighs: BooleanArray) {
            // Sudden 24px perpendicular jump + 6px lateral shift mid-payload!
            if (frameCount == 120) {
                cy += 24f
                cx += 6f
            }
            frameCount++

            val yPlane = ByteArray(w * h) { 18 }
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = cx,
                centerY = cy,
                angleRad = 0.03f,
                halfLengthPx = 54f,
                perspectiveC = 0f,
                slotHighs = slotHighs,
                ledRadiusPx = 4.5f,
                ledBoost = FloatArray(4) { 185f },
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            ts += framePeriodNs
        }

        repeat(5) { feed(BooleanArray(4) { false }) }
        feedFourLaneBurstFrames(ts, framePeriodNs, goldenBurst, reversed = false, renderAllSlots = ::feed)

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun tracker_bareTwoLedPairsWithOneLedGaps_coalescesEightPeaksAndDecodesGoldenPacket() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 480
        val h = 640
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        val angleRad = (14.0 * PI / 180.0).toFloat()
        val perspectiveC = 0.16f
        val halfLengthPx = 99f // 3 blob pitches * 66 px = 198 px

        var lockedPitch = 0f

        fun renderAndFeed(slotHighs: BooleanArray) {
            val yPlane = ByteArray(w * h) { 10 }
            paintPaired1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = 240f,
                centerY = 320f,
                angleRad = angleRad,
                halfLengthPx = halfLengthPx,
                perspectiveC = perspectiveC,
                slotHighs = slotHighs,
                ledRadiusPx = 4.2f,
                ledBoost = FloatArray(4) { 210f },
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            if (pipeline.state.value.trackingStatus == TrackingStatus.LOCKED && lockedPitch == 0f) {
                lockedPitch = pipeline.state.value.debug.stripPitchPx
            }
            ts += framePeriodNs
        }

        repeat(5) { renderAndFeed(BooleanArray(4) { false }) }
        feedFourLaneBurstFrames(ts, framePeriodNs, goldenBurst, reversed = false, renderAllSlots = ::renderAndFeed)

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(lockedPitch).isWithin(5.0f).of(66f)
        assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun tracker_diffusedTwoLedPairsWithOneLedGaps_tracksOvalBlobsAndDecodesGoldenPacket() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 480
        val h = 640
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        fun renderAndFeed(slotHighs: BooleanArray) {
            val yPlane = ByteArray(w * h) { 12 }
            paintPaired1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = 240f,
                centerY = 320f,
                angleRad = (-11.0 * PI / 180.0).toFloat(),
                halfLengthPx = 90f, // 3 pitches * 60 px
                perspectiveC = -0.10f,
                slotHighs = slotHighs,
                ledRadiusPx = 11f,
                ledBoost = FloatArray(4) { 165f },
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            ts += framePeriodNs
        }

        repeat(5) { renderAndFeed(BooleanArray(4) { false }) }
        feedFourLaneBurstFrames(ts, framePeriodNs, goldenBurst, reversed = false, renderAllSlots = ::renderAndFeed)

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun tracker_angleShiftSpecularLightingFluctuations_doesNotFalseLock() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        for (frameIdx in 0 until 24) {
            val yPlane = buildClutteredRoomScene(w, h, bgValue = 25)
            if (frameIdx >= 6) {
                val shift = (frameIdx - 6) % 5
                for (y in 180..192) {
                    val row = y * w
                    for (x in (70 + shift * 2)..(250 + shift * 2)) {
                        val cur = yPlane[row + x].toInt() and 0xFF
                        yPlane[row + x] = (cur + 24).coerceAtMost(255).toByte()
                    }
                }
                for (y in 182..190) {
                    val row = y * w
                    for (x in (75 + shift * 2)..(85 + shift * 2)) {
                        yPlane[row + x] = 130.toByte()
                    }
                }
            }

            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            ts += framePeriodNs

            assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)
        }
        assertThat(pipeline.state.value.clockTicksObserved).isEqualTo(0L)
    }

    @Test
    fun tracker_pedestalLowHighWithRoomClutter_locksPreBurstAndDecodesWithoutLosingTrack() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        val baseScene = buildClutteredRoomScene(w, h, bgValue = 12)
        val angleRad = (18.0 * PI / 180.0).toFloat()
        val perspectiveC = 0.16f
        val lowBoost = FloatArray(4) { 52f }
        val highBoost = FloatArray(4) { 205f }

        var preBurstLocked = false
        var minVisibleSlotsDuringBurst = 4
        var everLostLockDuringBurst = false
        var inBurst = false

        fun renderAndFeed(slotHighs: BooleanArray) {
            val yPlane = baseScene.copyOf()
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = 185f,
                centerY = 235f,
                angleRad = angleRad,
                halfLengthPx = 60f,
                perspectiveC = perspectiveC,
                slotHighs = slotHighs,
                ledRadiusPx = 4.5f,
                ledBoost = highBoost,
                lowBoost = lowBoost,
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            val state = pipeline.state.value
            if (!inBurst && state.trackingStatus == TrackingStatus.LOCKED) {
                preBurstLocked = true
            }
            if (inBurst && state.status != ReceiverStatus.CAPTURED) {
                if (state.trackingStatus != TrackingStatus.LOCKED) {
                    everLostLockDuringBurst = true
                }
                minVisibleSlotsDuringBurst = minOf(minVisibleSlotsDuringBurst, state.debug.litSlotCount)
            }
            ts += framePeriodNs
        }

        // 1. Steady LOW pedestal idle (no flicker yet) -> must stay SEARCHING (never false-lock
        //    onto static room brightness), then lock on the first Discovery flicker without losing track!
        repeat(5) { renderAndFeed(BooleanArray(4) { false }) }
        assertThat(preBurstLocked).isFalse()
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)

        // 2. Full Compact Discovery v5 + 100 ms LOW handover + 4-lane golden burst + trailing LOW pause
        inBurst = true
        feedFourLaneBurstFrames(ts, framePeriodNs, goldenBurst, reversed = false, renderAllSlots = ::renderAndFeed)

        assertThat(everLostLockDuringBurst).isFalse()
        assertThat(minVisibleSlotsDuringBurst).isEqualTo(4)

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_4)
        val dump = state.lastCapturedPacket!!
        assertThat(dump.linkCrcValid).isTrue()
        assertThat(dump.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun tracker_pedestalMixedLowHighHaloAndHandheldMotion_noOffByOneSlip() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        var curCx = 160f
        var curCy = 255f
        var curAngle = (-12.0 * PI / 180.0).toFloat()
        var curHalfLen = 58f // initial pitch = 38.67 px
        var driftActive = false
        var minVisibleSlotsDuringBurst = 4
        var everLostLockDuringBurst = false
        var maxPitchRelError = 0f

        val lowBoost = FloatArray(4) { 44f }
        val highBoost = FloatArray(4) { 230f }

        fun renderStep(slotHighs: BooleanArray) {
            if (driftActive) {
                curCx += 0.30f
                curCy -= 0.22f
                curAngle += 0.0010f
                curHalfLen *= 1.0004f
            }

            val yPlane = ByteArray(w * h) { 12 }
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = curCx,
                centerY = curCy,
                angleRad = curAngle,
                halfLengthPx = curHalfLen,
                perspectiveC = 0.10f,
                slotHighs = slotHighs,
                ledRadiusPx = 4.2f,
                ledBoost = highBoost,
                lowBoost = lowBoost,
                highRadiusPx = 11.5f, // wide blooming HIGH halo next to dim LOW edge LEDs
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            val state = pipeline.state.value
            if (driftActive && state.status != ReceiverStatus.CAPTURED) {
                if (state.trackingStatus != TrackingStatus.LOCKED) {
                    everLostLockDuringBurst = true
                }
                minVisibleSlotsDuringBurst = minOf(minVisibleSlotsDuringBurst, state.debug.litSlotCount)
                val expectedPitch = (2f * curHalfLen) / 3f
                val relErr = abs(state.debug.stripPitchPx - expectedPitch) / expectedPitch
                maxPitchRelError = maxOf(maxPitchRelError, relErr)
            }
            ts += framePeriodNs
        }

        // Static pre-burst LOW stays SEARCHING until flicker begins, then locks on first pulse.
        repeat(5) { renderStep(BooleanArray(4) { false }) }
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)

        // Start continuous handheld drift + rotation + zoom through entire burst
        driftActive = true
        feedFourLaneBurstFrames(ts, framePeriodNs, goldenBurst, reversed = false, renderAllSlots = ::renderStep)

        assertThat(everLostLockDuringBurst).isFalse()
        assertThat(minVisibleSlotsDuringBurst).isEqualTo(4)
        assertThat(maxPitchRelError).isLessThan(0.15f)

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.lastCapturedPacket!!.linkCrcValid).isTrue()
        assertThat(state.lastCapturedPacket.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun tracker_temporalFlashLockFromNonZeroLowPedestal_preservesPedestalAndDecodes() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        val lowBoost = FloatArray(4) { 55f }
        val highBoost = FloatArray(4) { 205f }
        var minLitAfterLock = 4

        fun renderAt(cx: Float, cy: Float, slotHighs: BooleanArray) {
            val yPlane = ByteArray(w * h) { 10 }
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = cx,
                centerY = cy,
                angleRad = 0.05f,
                halfLengthPx = 54f,
                perspectiveC = 0f,
                slotHighs = slotHighs,
                ledRadiusPx = 4.5f,
                ledBoost = highBoost,
                lowBoost = lowBoost,
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            val state = pipeline.state.value
            if (state.trackingStatus == TrackingStatus.LOCKED && state.status != ReceiverStatus.CAPTURED) {
                minLitAfterLock = minOf(minLitAfterLock, state.debug.litSlotCount)
            }
            ts += framePeriodNs
        }

        // Only 2 static pre-burst LOW frames (< SPATIAL_CONFIRM_FRAMES = 3) so bgGrid absorbs
        // the LOW pedestal at (180, 240) while spatial confirmation has NOT locked yet.
        // Discovery cell 0 then flashes LOW -> HIGH, forcing temporal flash lock + samplePreFlashGapBg!
        repeat(2) { renderAt(180f, 240f, BooleanArray(4) { false }) }
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)

        feedFourLaneBurstFrames(ts, framePeriodNs, goldenBurst, reversed = false) { highs ->
            renderAt(180f, 240f, highs)
        }

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(minLitAfterLock).isEqualTo(4)
        assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun tracker_pairedTwoLedBlobsWithLowHighPedestal_locksPreBurstAndDecodesGoldenPacket() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 480
        val h = 640
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        val angleRad = (14.0 * PI / 180.0).toFloat()
        val perspectiveC = 0.14f
        val halfLengthPx = 99f // 3 blob pitches * 66 px = 198 px
        val lowBoost = FloatArray(4) { 55f }
        val highBoost = FloatArray(4) { 215f }

        var lockedPitch = 0f

        fun renderAndFeed(slotHighs: BooleanArray) {
            val yPlane = ByteArray(w * h) { 10 }
            paintPaired1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = 240f,
                centerY = 320f,
                angleRad = angleRad,
                halfLengthPx = halfLengthPx,
                perspectiveC = perspectiveC,
                slotHighs = slotHighs,
                ledRadiusPx = 4.2f,
                ledBoost = highBoost,
                lowBoost = lowBoost,
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            if (pipeline.state.value.trackingStatus == TrackingStatus.LOCKED && lockedPitch == 0f) {
                lockedPitch = pipeline.state.value.debug.stripPitchPx
            }
            ts += framePeriodNs
        }

        // Static pre-burst LOW does not false-lock; locks on first Discovery flash at true paired pitch.
        repeat(5) { renderAndFeed(BooleanArray(4) { false }) }
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)

        feedFourLaneBurstFrames(ts, framePeriodNs, goldenBurst, reversed = false, renderAllSlots = ::renderAndFeed)
        assertThat(lockedPitch).isWithin(5.0f).of(66f)

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun tracker_eightLedPedestalStrip_locksPreBurstAndDecodesV5GoldenPacket() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 480
        val h = 640
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        val lowBoost = FloatArray(8) { 54f }
        val highBoost = FloatArray(8) { 215f }

        fun renderAndFeed(slotHighs: BooleanArray) {
            val yPlane = ByteArray(w * h) { 10 }
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = 240f,
                centerY = 320f,
                angleRad = (8.0 * PI / 180.0).toFloat(),
                halfLengthPx = 154f, // 7 pitches * 44 px = 308 px
                perspectiveC = 0.08f,
                slotHighs = slotHighs,
                ledRadiusPx = 4.2f,
                ledBoost = highBoost,
                lowBoost = lowBoost,
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            ts += framePeriodNs
        }

        // Static pre-burst 8-LED LOW stays SEARCHING until flicker begins, then locks on all 8 LEDs!
        repeat(5) { renderAndFeed(BooleanArray(8) { false }) }
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)

        feedParallelBurstFrames(ts, framePeriodNs, laneCount = 8, payloadBytes = goldenBurst, renderAllSlots = ::renderAndFeed)

        val state = pipeline.state.value
        assertThat(state.regions).hasSize(8)
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_8)
        assertThat(state.lastCapturedPacket!!.linkCrcValid).isTrue()
        assertThat(state.lastCapturedPacket.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun tracker_twoLedPedestalStrip_retargetsOnV5DiscoveryAndDecodesGoldenPacket() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        val lowBoost = FloatArray(2) { 58f }
        val highBoost = FloatArray(2) { 215f }

        fun renderAndFeed(slotHighs: BooleanArray) {
            val yPlane = ByteArray(w * h) { 10 }
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = 180f,
                centerY = 240f,
                angleRad = (-6.0 * PI / 180.0).toFloat(),
                halfLengthPx = 36f, // 2 LEDs separated by 72 px
                perspectiveC = 0f,
                slotHighs = slotHighs,
                ledRadiusPx = 5.5f,
                ledBoost = highBoost,
                lowBoost = lowBoost,
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            ts += framePeriodNs
        }

        // Before discovery, 2 LEDs must NOT auto-lock (avoids false-locking on partial 4-LED strips).
        repeat(5) { renderAndFeed(BooleanArray(2) { false }) }
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)

        // Discovery v5 (51 24 AB) validates via global brightness -> retargets tracker to 2 lanes
        // during the 100 ms LOW handover -> locks onto both glowing LOW LEDs -> decodes golden packet!
        feedParallelBurstFrames(ts, framePeriodNs, laneCount = 2, payloadBytes = goldenBurst, renderAllSlots = ::renderAndFeed)

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_2)
        assertThat(state.trackingStatus).isEqualTo(TrackingStatus.LOCKED)
        assertThat(state.regions).hasSize(2)
        assertThat(state.lastCapturedPacket!!.linkCrcValid).isTrue()
        assertThat(state.lastCapturedPacket.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun tracker_twoLaneGroupedPairsGapZero_keepsFourSlotLockMapsLogicalLanesAndDecodesBothDirections() {
        for (reversed in listOf(false, true)) {
            val tracker = OpticalStripTracker()
            val sampler = RoiBlobSampler(autoAdaptive = true)
            val pipeline = OpticalReceiverPipeline(
                blobSampler = sampler,
                blobDetector = tracker,
            )

            val w = 360
            val h = 480
            val framePeriodNs = 16_666_667L
            var ts = 1_000_000_000L

            // 2 logical lanes x 2 LEDs/lane, GapLeds = 0 -> 4 evenly spaced LEDs [L0, L0, L1, L1].
            // Simulate realistic LowBrightness = 2 vs HighBrightness = 40 (dim LOW pedestal during handover).
            val lowBoost = FloatArray(4) { 28f }
            val highBoost = FloatArray(4) { 215f }
            var sawLockDropAfterLock = false
            var everLocked = false

            fun renderAndFeed(laneHighs: BooleanArray) {
                require(laneHighs.size == 2)
                val ledHighs = booleanArrayOf(laneHighs[0], laneHighs[0], laneHighs[1], laneHighs[1])
                val yPlane = ByteArray(w * h) { 10 }
                paint1DStrip(
                    buffer = yPlane,
                    width = w,
                    height = h,
                    centerX = 180f,
                    centerY = 240f,
                    angleRad = (7.0 * PI / 180.0).toFloat(),
                    halfLengthPx = 66f, // 4 LEDs spaced 44 px apart
                    perspectiveC = 0.04f,
                    slotHighs = ledHighs,
                    ledRadiusPx = 4.5f,
                    ledBoost = highBoost,
                    lowBoost = lowBoost,
                )
                pipeline.onFrame(
                    LuminanceFrame(
                        width = w,
                        height = h,
                        rowStride = w,
                        pixelStride = 1,
                        rotationDegrees = 0,
                        timestampNs = ts,
                        yPlane = yPlane,
                    ),
                )
                val status = pipeline.state.value.trackingStatus
                if (status == TrackingStatus.LOCKED) {
                    everLocked = true
                } else if (everLocked) {
                    sawLockDropAfterLock = true
                }
                ts += framePeriodNs
            }

            // Pre-burst dim LOW pedestal + full 2-lane v5 discovery (51 24 AB) + 100 ms LOW handover + payload.
            repeat(5) { renderAndFeed(BooleanArray(2) { false }) }
            feedParallelBurstFrames(
                startTs = ts,
                framePeriodNs = framePeriodNs,
                laneCount = 2,
                payloadBytes = goldenBurst,
                reversed = reversed,
                renderAllSlots = ::renderAndFeed,
            )

            val state = pipeline.state.value
            assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_2)
            assertThat(state.trackingStatus).isEqualTo(TrackingStatus.LOCKED)
            assertThat(sawLockDropAfterLock).isFalse()
            // 4 physical LED slots must stay mapped as logical lanes [L0, L0, L1, L1] (no 4-lane assumption).
            assertThat(state.regions).hasSize(4)
            assertThat(state.regions.map { it.laneIndex }).containsExactly(0, 0, 1, 1).inOrder()
            assertThat(state.activeDirection).isEqualTo(
                if (reversed) DetectedBitDirection.REVERSED else DetectedBitDirection.FORWARD,
            )
            assertThat(state.lastCapturedPacket!!.linkCrcValid).isTrue()
            assertThat(state.lastCapturedPacket.payloadBytes).isEqualTo(goldenPayload)
        }
    }

    @Test
    fun tracker_twoLaneGroupedPairsWithOneLedGap_coalescesTwoLanesAndDecodesBothDirections() {
        for (reversed in listOf(false, true)) {
            val tracker = OpticalStripTracker()
            val sampler = RoiBlobSampler(autoAdaptive = true)
            val pipeline = OpticalReceiverPipeline(
                blobSampler = sampler,
                blobDetector = tracker,
            )

            val w = 360
            val h = 480
            val framePeriodNs = 16_666_667L
            var ts = 1_000_000_000L

            // Exact OpticalOutputStrip.ino layout: Lanes = 2, BlobLeds = 2, GapLeds = 1 -> [L0, L0, _, L1, L1].
            val lowBoost = 32f
            val highBoost = 215f

            fun renderAndFeed(laneHighs: BooleanArray) {
                require(laneHighs.size == 2)
                val yPlane = ByteArray(w * h) { 10 }
                paintGrouped1DStrip(
                    buffer = yPlane,
                    width = w,
                    height = h,
                    centerX = 180f,
                    centerY = 240f,
                    angleRad = (-5.0 * PI / 180.0).toFloat(),
                    ledStepPx = 28f, // 2-LED pair spacing 28 px; lane-to-lane pitch 84 px
                    laneHighs = laneHighs,
                    blobLeds = 2,
                    gapLeds = 1,
                    ledRadiusPx = 4.2f,
                    highBoost = highBoost,
                    lowBoost = lowBoost,
                )
                pipeline.onFrame(
                    LuminanceFrame(
                        width = w,
                        height = h,
                        rowStride = w,
                        pixelStride = 1,
                        rotationDegrees = 0,
                        timestampNs = ts,
                        yPlane = yPlane,
                    ),
                )
                ts += framePeriodNs
            }

            repeat(5) { renderAndFeed(BooleanArray(2) { false }) }
            feedParallelBurstFrames(
                startTs = ts,
                framePeriodNs = framePeriodNs,
                laneCount = 2,
                payloadBytes = goldenBurst,
                reversed = reversed,
                renderAllSlots = ::renderAndFeed,
            )

            val state = pipeline.state.value
            assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_2)
            assertThat(state.trackingStatus).isEqualTo(TrackingStatus.LOCKED)
            assertThat(state.regions).hasSize(2)
            assertThat(state.regions.map { it.laneIndex }).containsExactly(0, 1).inOrder()
            assertThat(state.activeDirection).isEqualTo(
                if (reversed) DetectedBitDirection.REVERSED else DetectedBitDirection.FORWARD,
            )
            assertThat(state.lastCapturedPacket!!.linkCrcValid).isTrue()
            assertThat(state.lastCapturedPacket.payloadBytes).isEqualTo(goldenPayload)
        }
    }

    @Test
    fun tracker_fifteenLedSingleLaneStrip_collapsesToOneLaneAndStaysOneLaneAcrossLoops() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 480
        val h = 640
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        // Exact OpticalOutputStrip.ino single-lane setup: 15 LEDs all flashing together (50 05 BB).
        val ledCount = 15
        val lowBoost = FloatArray(ledCount) { 48f }
        val highBoost = FloatArray(ledCount) { 215f }

        var sawOneLaneValidated = false
        var revertedAfterValidation = false

        fun renderAndFeed(isHigh: Boolean) {
            val yPlane = ByteArray(w * h) { 10 }
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = 240f,
                centerY = 320f,
                angleRad = (4.0 * PI / 180.0).toFloat(),
                halfLengthPx = 196f, // 14 pitches * 28 px = 392 px across 15 LEDs
                perspectiveC = 0.03f,
                slotHighs = BooleanArray(ledCount) { isHigh },
                ledRadiusPx = 4.2f,
                ledBoost = highBoost,
                lowBoost = lowBoost,
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            val s = pipeline.state.value
            if (s.activeProfile == OpticalProfile.LANES_1) {
                sawOneLaneValidated = true
            } else if (sawOneLaneValidated) {
                revertedAfterValidation = true
            }
            if (sawOneLaneValidated && s.trackingStatus == TrackingStatus.LOCKED) {
                // Once 1-lane is validated, every tracked region must stay mapped to logical lane 0.
                assertThat(s.regions.all { it.laneIndex == 0 }).isTrue()
            }
            ts += framePeriodNs
        }

        fun feedOneLaneBurst() {
            val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
            val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_1)
            val payLevels = FourBFiveB.encodeMonochromeLevels(goldenBurst)
            val discStart = ts
            val discEnd = discStart + discLevels.size * cellNs
            val payStart = discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
            val payEnd = payStart + payLevels.size * cellNs
            while (ts < payEnd + DiscoveryProtocol.TRAILING_PAUSE_NS) {
                val high = when {
                    ts < discEnd -> {
                        val idx = ((ts - discStart) / cellNs).toInt().coerceIn(0, discLevels.lastIndex)
                        discLevels[idx]
                    }
                    ts < payStart -> false
                    ts < payEnd -> {
                        val idx = ((ts - payStart) / cellNs).toInt().coerceIn(0, payLevels.lastIndex)
                        payLevels[idx]
                    }
                    else -> false
                }
                renderAndFeed(high)
            }
        }

        // Pre-burst steady LOW on 15 LEDs must NOT statically lock before flicker begins.
        repeat(5) { renderAndFeed(false) }
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)

        // Loop 1: Full 1-lane v5 discovery (50 05 BB) + payload -> collapses to true 1-slot lock & captures!
        feedOneLaneBurst()
        val afterLoop1 = pipeline.state.value
        assertThat(afterLoop1.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(afterLoop1.captureSequence).isEqualTo(1L)
        assertThat(afterLoop1.activeProfile).isEqualTo(OpticalProfile.LANES_1)
        assertThat(afterLoop1.regions).hasSize(1)
        assertThat(afterLoop1.regions.all { it.laneIndex == 0 }).isTrue()
        assertThat(afterLoop1.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayload)

        // Repeat pause (1 s steady LOW) + Loop 2: MUST stay locked on 1-lane (never revert to 8 lanes)!
        repeat(60) { renderAndFeed(false) }
        feedOneLaneBurst()
        val afterLoop2 = pipeline.state.value
        assertThat(afterLoop2.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(afterLoop2.captureSequence).isEqualTo(2L)
        assertThat(afterLoop2.activeProfile).isEqualTo(OpticalProfile.LANES_1)
        assertThat(afterLoop2.regions).hasSize(1)
        assertThat(afterLoop2.regions.all { it.laneIndex == 0 }).isTrue()
        assertThat(revertedAfterValidation).isFalse()
    }

    @Test
    fun tracker_offCenterSingleLedMonochrome_discoversGloballyLocksOneLaneAndDecodes() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        // Static bright window right over the center manual reticles while a SINGLE off-center LED
        // flashes in the top-left corner with zero LOW pedestal!
        val baseScene = ByteArray(w * h) { 12 }
        for (y in 200..280) {
            for (x in 110..250) {
                baseScene[y * w + x] = 225.toByte()
            }
        }

        fun renderAndFeed(isHigh: Boolean) {
            val yPlane = baseScene.copyOf()
            if (isHigh) {
                paintSingleLed(
                    buffer = yPlane,
                    width = w,
                    height = h,
                    cx = 64f,
                    cy = 88f,
                    radiusPx = 6f,
                    boost = 210f,
                )
            }
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            ts += framePeriodNs
        }

        repeat(5) { renderAndFeed(false) }
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)

        val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
        val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_1)
        val payLevels = FourBFiveB.encodeMonochromeLevels(goldenBurst)
        val discStart = ts
        val discEnd = discStart + discLevels.size * cellNs
        val payStart = discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
        val payEnd = payStart + payLevels.size * cellNs
        while (ts < payEnd + DiscoveryProtocol.TRAILING_PAUSE_NS) {
            val high = when {
                ts < discEnd -> discLevels[((ts - discStart) / cellNs).toInt().coerceIn(0, discLevels.lastIndex)]
                ts < payStart -> false
                ts < payEnd -> payLevels[((ts - payStart) / cellNs).toInt().coerceIn(0, payLevels.lastIndex)]
                else -> false
            }
            renderAndFeed(high)
        }

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_1)
        assertThat(state.trackingStatus).isEqualTo(TrackingStatus.LOCKED)
        assertThat(state.regions).hasSize(1)
        assertThat(state.regions[0].laneIndex).isEqualTo(0)
        assertThat(state.lastCapturedPacket!!.linkCrcValid).isTrue()
        assertThat(state.lastCapturedPacket.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun tracker_offCenterTwoLedStripWithBlackLowHandover_discoversGloballyLocksImmediatelyAndDecodes() {
        for (reversed in listOf(false, true)) {
            val tracker = OpticalStripTracker()
            val sampler = RoiBlobSampler(autoAdaptive = true)
            val pipeline = OpticalReceiverPipeline(
                blobSampler = sampler,
                blobDetector = tracker,
            )

            val w = 360
            val h = 480
            val framePeriodNs = 16_666_667L
            var ts = 1_000_000_000L

            // Off-center 2-LED strip with COMPLETELY DARK LOW (lowBoost = 0f), far from center reticles.
            fun renderAndFeed(slotHighs: BooleanArray) {
                val yPlane = ByteArray(w * h) { 10 }
                paint1DStrip(
                    buffer = yPlane,
                    width = w,
                    height = h,
                    centerX = 110f,
                    centerY = 390f,
                    angleRad = (10.0 * PI / 180.0).toFloat(),
                    halfLengthPx = 38f, // 2 LEDs separated by 76 px
                    perspectiveC = 0f,
                    slotHighs = slotHighs,
                    ledRadiusPx = 5.0f,
                    ledBoost = FloatArray(2) { 215f },
                    lowBoost = null,
                )
                pipeline.onFrame(
                    LuminanceFrame(
                        width = w,
                        height = h,
                        rowStride = w,
                        pixelStride = 1,
                        rotationDegrees = 0,
                        timestampNs = ts,
                        yPlane = yPlane,
                    ),
                )
                ts += framePeriodNs
            }

            repeat(5) { renderAndFeed(BooleanArray(2) { false }) }
            assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)

            feedParallelBurstFrames(
                startTs = ts,
                framePeriodNs = framePeriodNs,
                laneCount = 2,
                payloadBytes = goldenBurst,
                reversed = reversed,
                renderAllSlots = ::renderAndFeed,
            )

            val state = pipeline.state.value
            assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_2)
            assertThat(state.trackingStatus).isEqualTo(TrackingStatus.LOCKED)
            assertThat(state.regions).hasSize(2)
            assertThat(state.activeDirection).isEqualTo(
                if (reversed) DetectedBitDirection.REVERSED else DetectedBitDirection.FORWARD,
            )
            assertThat(state.lastCapturedPacket!!.linkCrcValid).isTrue()
            assertThat(state.lastCapturedPacket.payloadBytes).isEqualTo(goldenPayload)
        }
    }

    @Test
    fun tracker_wrongStaticLockElsewhere_globalDiscoveryOverridesAndRelocksFlashingLamp() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        fun renderAndFeed(laneHighs: BooleanArray) {
            val yPlane = ByteArray(w * h) { 10 }
            // Static decoy 4-LED strip at top-right that NEVER modulates (causes tracker to pre-lock).
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = 240f,
                centerY = 100f,
                angleRad = 0f,
                halfLengthPx = 54f,
                perspectiveC = 0f,
                slotHighs = BooleanArray(4) { true },
                ledRadiusPx = 4.2f,
                ledBoost = FloatArray(4) { 140f },
            )
            // Actual flashing 2-lane [L0, L0, _, L1, L1] lamp in the bottom half with dim LOW.
            paintGrouped1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = 140f,
                centerY = 350f,
                angleRad = (-6.0 * PI / 180.0).toFloat(),
                ledStepPx = 26f,
                laneHighs = laneHighs,
                blobLeds = 2,
                gapLeds = 1,
                ledRadiusPx = 4.2f,
                highBoost = 215f,
                lowBoost = 10f,
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            ts += framePeriodNs
        }

        // Static 4-LED decoy at top-right NEVER modulates -> tracker must ignore it completely!
        repeat(18) { renderAndFeed(BooleanArray(2) { false }) }
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)

        // Now the real 2-lane lamp flashes elsewhere -> tracker follows the flickering 2-lane lamp
        // directly (ignoring the static 4-LED decoy) and captures!
        feedParallelBurstFrames(
            startTs = ts,
            framePeriodNs = framePeriodNs,
            laneCount = 2,
            payloadBytes = goldenBurst,
            reversed = false,
            renderAllSlots = ::renderAndFeed,
        )

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_2)
        assertThat(state.trackingStatus).isEqualTo(TrackingStatus.LOCKED)
        assertThat(state.regions).hasSize(2)
        assertThat(state.lastCapturedPacket!!.linkCrcValid).isTrue()
        assertThat(state.lastCapturedPacket.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun tracker_threeLevelOffToHighLowWithWideWallHalo_globalDiscoveryDecodesWithoutBaselineDrift() {
        // Off-center 1-lane lamp starting from BLACK idle (OFF=8) into 3-level burst
        // (HIGH=255, LOW=145) surrounded by a wide dim wall-reflection halo (HIGH=50, LOW=15).
        // Global discovery must read the core modulating lamp's raw luminance without DC drift
        // from decaying modMinGrid or dilution from the wall halo across all 39 discovery cells.
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 320
        val h = 240
        val baseScene = ByteArray(w * h) { 8.toByte() }
        var ts = 1_000_000_000L
        val framePeriodNs = 16_666_667L

        fun renderAndFeed(stateMode: Int) {
            // stateMode: 0 = OFF (black pause), 1 = LOW pedestal, 2 = HIGH
            val buf = baseScene.copyOf()
            if (stateMode > 0) {
                // Wide dim wall-reflection halo around the lamp.
                val haloBoost = if (stateMode == 2) 45f else 12f
                paintSingleLed(buf, w, h, cx = 230f, cy = 85f, radiusPx = 42f, boost = haloBoost)
                // Bright core LED.
                val coreBoost = if (stateMode == 2) 247f else 138f
                paintSingleLed(buf, w, h, cx = 230f, cy = 85f, radiusPx = 9f, boost = coreBoost)
            }
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    yPlane = buf,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                ),
            )
            ts += framePeriodNs
        }

        // 500 ms BLACK idle pause before burst start.
        repeat(30) { renderAndFeed(0) }
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)

        val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
        val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_1)
        val payLevels = FourBFiveB.encodeMonochromeLevels(goldenBurst)
        val discStart = ts
        val discEnd = discStart + discLevels.size * cellNs
        val payStart = discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
        val payEnd = payStart + payLevels.size * cellNs
        while (ts < payEnd + DiscoveryProtocol.TRAILING_PAUSE_NS) {
            val mode = when {
                ts < discEnd -> if (discLevels[((ts - discStart) / cellNs).toInt().coerceIn(0, discLevels.lastIndex)]) 2 else 1
                ts < payStart -> 1
                ts < payEnd -> if (payLevels[((ts - payStart) / cellNs).toInt().coerceIn(0, payLevels.lastIndex)]) 2 else 1
                else -> 1
            }
            renderAndFeed(mode)
        }

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_1)
        assertThat(state.trackingStatus).isEqualTo(TrackingStatus.LOCKED)
        assertThat(state.regions).hasSize(1)
        assertThat(state.lastCapturedPacket!!.linkCrcValid).isTrue()
        assertThat(state.lastCapturedPacket.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun tracker_staticHighBrightnessDistractorsWithNoFlicker_staysSearching() {
        val tracker = OpticalStripTracker()
        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        val scene = buildClutteredRoomScene(w, h, bgValue = 16)
        // Bright static 4-LED strip + bright ceiling light + bright desk spot, all completely static.
        paint1DStrip(
            buffer = scene,
            width = w,
            height = h,
            centerX = 180f,
            centerY = 160f,
            angleRad = 0.08f,
            halfLengthPx = 60f,
            perspectiveC = 0.05f,
            slotHighs = BooleanArray(4) { true },
            ledRadiusPx = 5.0f,
            ledBoost = FloatArray(4) { 235f },
        )
        paintSingleLed(scene, w, h, cx = 80f, cy = 340f, radiusPx = 14f, boost = 240f)
        paintSingleLed(scene, w, h, cx = 285f, cy = 360f, radiusPx = 10f, boost = 235f)

        repeat(35) {
            val result = tracker.detect(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = scene,
                ),
            )
            assertThat(result).isEqualTo(BlobDetectionResult.NotDetected)
            ts += framePeriodNs
        }
    }

    @Test
    fun tracker_brightStaticLampNextToDimmerFlickeringMonoLamp_tracksFlickerWithoutJumpingToStatic() {
        for (lowBoost in listOf(0f, 45f)) {
            val tracker = OpticalStripTracker()
            val sampler = RoiBlobSampler(autoAdaptive = true)
            val pipeline = OpticalReceiverPipeline(
                blobSampler = sampler,
                blobDetector = tracker,
            )

            val w = 360
            val h = 480
            val framePeriodNs = 16_666_667L
            var ts = 1_000_000_000L

            val flickerX = 150f
            val flickerY = 240f
            // Static bright lamp sitting right next to the flickering lamp (only 32 px away — well
            // inside 1-lane measureLocalCentroid & tryVisualCutoutRecenter search radii!).
            val staticX = 182f
            val staticY = 240f

            val baseScene = ByteArray(w * h) { 10 }
            paintSingleLed(baseScene, w, h, cx = staticX, cy = staticY, radiusPx = 7.5f, boost = 245f)

            var lockedBeforeDiscoveryDone = false
            var everJumpedToStatic = false

            fun renderAndFeed(isHigh: Boolean) {
                val buf = baseScene.copyOf()
                val boost = if (isHigh) 185f else lowBoost
                if (boost > 0f) {
                    paintSingleLed(buf, w, h, cx = flickerX, cy = flickerY, radiusPx = 6.5f, boost = boost)
                }
                pipeline.onFrame(
                    LuminanceFrame(
                        width = w,
                        height = h,
                        rowStride = w,
                        pixelStride = 1,
                        rotationDegrees = 0,
                        timestampNs = ts,
                        yPlane = buf,
                    ),
                )
                val s = pipeline.state.value
                if (s.trackingStatus == TrackingStatus.LOCKED) {
                    if (s.discoveryStage == DiscoveryStage.TRAINING || s.discoveryStage == DiscoveryStage.READING_DESCRIPTOR) {
                        lockedBeforeDiscoveryDone = true
                    }
                    val cxPx = s.regions[0].center.x * (w - 1)
                    val cyPx = s.regions[0].center.y * (h - 1)
                    val distToFlicker = hypot((cxPx - flickerX).toDouble(), (cyPx - flickerY).toDouble())
                    val distToStatic = hypot((cxPx - staticX).toDouble(), (cyPx - staticY).toDouble())
                    if (distToStatic < distToFlicker) {
                        everJumpedToStatic = true
                    }
                }
                ts += framePeriodNs
            }

            // Static phase before flicker: must NOT lock onto the bright static lamp!
            repeat(12) { renderAndFeed(false) }
            assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)

            val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
            val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_1)
            val payLevels = FourBFiveB.encodeMonochromeLevels(goldenBurst)
            val discStart = ts
            val discEnd = discStart + discLevels.size * cellNs
            val payStart = discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
            val payEnd = payStart + payLevels.size * cellNs
            while (ts < payEnd + DiscoveryProtocol.TRAILING_PAUSE_NS) {
                val high = when {
                    ts < discEnd -> discLevels[((ts - discStart) / cellNs).toInt().coerceIn(0, discLevels.lastIndex)]
                    ts < payStart -> false
                    ts < payEnd -> payLevels[((ts - payStart) / cellNs).toInt().coerceIn(0, payLevels.lastIndex)]
                    else -> false
                }
                renderAndFeed(high)
            }

            val state = pipeline.state.value
            assertThat(lockedBeforeDiscoveryDone).isTrue()
            assertThat(everJumpedToStatic).isFalse()
            assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_1)
            assertThat(state.lastCapturedPacket!!.linkCrcValid).isTrue()
            assertThat(state.lastCapturedPacket.payloadBytes).isEqualTo(goldenPayload)
        }
    }

    @Test
    fun tracker_lockedLampGoesStaticWhileAnotherLampFlickers_evictsStaticLockAndFollowsNewFlicker() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        val lampAY = 100f
        val lampBY = 370f

        fun renderAndFeed(lampAOn: Boolean, lampBOn: Boolean) {
            val buf = ByteArray(w * h) { 10 }
            if (lampAOn) {
                paint1DStrip(
                    buffer = buf,
                    width = w,
                    height = h,
                    centerX = 220f,
                    centerY = lampAY,
                    angleRad = 0f,
                    halfLengthPx = 54f,
                    perspectiveC = 0f,
                    slotHighs = BooleanArray(4) { true },
                    ledRadiusPx = 4.5f,
                    ledBoost = FloatArray(4) { 215f },
                )
            }
            if (lampBOn) {
                paintSingleLed(buf, w, h, cx = 110f, cy = lampBY, radiusPx = 7f, boost = 205f)
            }
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = buf,
                ),
            )
            ts += framePeriodNs
        }

        // 1. Lamp A (4-LED strip at y=100) flashes once so the tracker legitimately locks onto Lamp A.
        repeat(4) { renderAndFeed(lampAOn = false, lampBOn = false) }
        repeat(3) { renderAndFeed(lampAOn = true, lampBOn = false) }
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.LOCKED)
        assertThat(pipeline.state.value.regions).hasSize(4)
        assertThat(pipeline.state.value.regions[0].center.y * (h - 1)).isWithin(12f).of(lampAY)

        // 2. Lamp A now stays SOLID STATIC ON (225 brightness, never dark!) for 400 ms while
        //    Lamp B (1-lane bulb at y=370) begins flickering a complete Discovery v5 + golden burst.
        repeat(24) { renderAndFeed(lampAOn = true, lampBOn = false) }

        val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
        val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_1)
        val payLevels = FourBFiveB.encodeMonochromeLevels(goldenBurst)
        val discStart = ts
        val discEnd = discStart + discLevels.size * cellNs
        val payStart = discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
        val payEnd = payStart + payLevels.size * cellNs
        var switchedToLampBDuringDiscovery = false
        while (ts < payEnd + DiscoveryProtocol.TRAILING_PAUSE_NS) {
            val high = when {
                ts < discEnd -> discLevels[((ts - discStart) / cellNs).toInt().coerceIn(0, discLevels.lastIndex)]
                ts < payStart -> false
                ts < payEnd -> payLevels[((ts - payStart) / cellNs).toInt().coerceIn(0, payLevels.lastIndex)]
                else -> false
            }
            renderAndFeed(lampAOn = true, lampBOn = high)
            val s = pipeline.state.value
            if (ts < discEnd && s.trackingStatus == TrackingStatus.LOCKED) {
                val meanY = s.regions.map { it.center.y * (h - 1) }.average().toFloat()
                if (abs(meanY - lampBY) < 25f) {
                    switchedToLampBDuringDiscovery = true
                }
            }
        }

        val state = pipeline.state.value
        assertThat(switchedToLampBDuringDiscovery).isTrue()
        com.google.common.truth.Truth.assertWithMessage("logs:\n${logs.joinToString("\n")}")
            .that(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_1)
        assertThat(state.trackingStatus).isEqualTo(TrackingStatus.LOCKED)
        assertThat(state.regions).hasSize(1)
        assertThat(state.regions[0].center.y * (h - 1)).isWithin(15f).of(lampBY)
        assertThat(state.lastCapturedPacket!!.linkCrcValid).isTrue()
        assertThat(state.lastCapturedPacket.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun tracker_lockedLampGoesStaticWithNoOtherFlicker_releasesAfterIdleTimeout() {
        val tracker = OpticalStripTracker()
        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        fun makeFrame(on: Boolean): LuminanceFrame {
            val buf = ByteArray(w * h) { 10 }
            if (on) {
                paint1DStrip(
                    buffer = buf,
                    width = w,
                    height = h,
                    centerX = 180f,
                    centerY = 240f,
                    angleRad = 0f,
                    halfLengthPx = 54f,
                    perspectiveC = 0f,
                    slotHighs = BooleanArray(4) { true },
                    ledRadiusPx = 4.5f,
                    ledBoost = FloatArray(4) { 215f },
                )
            }
            return LuminanceFrame(
                width = w,
                height = h,
                rowStride = w,
                pixelStride = 1,
                rotationDegrees = 0,
                timestampNs = ts,
                yPlane = buf,
            ).also { ts += framePeriodNs }
        }

        // Flash once to lock.
        repeat(4) { tracker.detect(makeFrame(false)) }
        assertThat(tracker.detect(makeFrame(true))).isInstanceOf(BlobDetectionResult.Locked::class.java)

        // Stay solid static ON for 1.0 s (within repeat-pause window) -> still locked.
        repeat(60) {
            assertThat(tracker.detect(makeFrame(true))).isInstanceOf(BlobDetectionResult.Locked::class.java)
        }

        // Continue solid static ON past 2.5 s total -> drops static lock and stays NotDetected!
        var finalResult: BlobDetectionResult = BlobDetectionResult.NotDetected
        repeat(100) {
            finalResult = tracker.detect(makeFrame(true))
        }
        assertThat(finalResult).isEqualTo(BlobDetectionResult.NotDetected)
    }

    @Test
    fun tracker_twoLaneOffByOneShiftDuringDarkCell_recoversBothSlotsAndDecodesPacket() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val w = 360
        val h = 640
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        val pitchPx = 30f
        var stripCenterX = 110f // Initial LEDs at x = 95 and x = 125
        val stripCenterY = 258f

        fun renderAndFeed(slotHighs: BooleanArray) {
            val yPlane = ByteArray(w * h) { 8 }
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = stripCenterX,
                centerY = stripCenterY,
                angleRad = (4.0 * PI / 180.0).toFloat(),
                halfLengthPx = pitchPx * 0.5f,
                perspectiveC = 0f,
                slotHighs = slotHighs,
                ledRadiusPx = 3.5f,
                ledBoost = FloatArray(2) { 225f },
                lowBoost = FloatArray(2) { 36f },
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            ts += framePeriodNs
        }

        // First burst locks cleanly onto 2 lanes at centerX = 110 (LEDs at 95 and 125).
        repeat(5) { renderAndFeed(BooleanArray(2) { false }) }
        feedParallelBurstFrames(
            startTs = ts,
            framePeriodNs = framePeriodNs,
            laneCount = 2,
            payloadBytes = goldenBurst,
            reversed = false,
            renderAllSlots = ::renderAndFeed,
        )
        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(pipeline.state.value.captureSequence).isEqualTo(1L)

        // Sudden 1-pitch shift during a dark pause: strip jumps right by +30 px to centerX = 140
        // (LEDs now at 125 and 155), so old Slot 0 (95) lands in empty black space while old
        // Slot 1 (125) lands directly on new LED 0!
        repeat(4) { renderAndFeed(BooleanArray(2) { false }) }
        stripCenterX += pitchPx // New LEDs at x = 125 and x = 155
        repeat(4) { renderAndFeed(BooleanArray(2) { false }) }

        // Next 2-lane burst MUST recover both slots onto [125, 155] (never trapped on [95, 125])
        // and decode the second packet cleanly!
        feedParallelBurstFrames(
            startTs = ts,
            framePeriodNs = framePeriodNs,
            laneCount = 2,
            payloadBytes = goldenBurst,
            reversed = false,
            renderAllSlots = ::renderAndFeed,
        )

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.captureSequence).isEqualTo(2L)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_2)
        assertThat(state.regions).hasSize(2)
        val xs = state.regions.map { it.center.x * (w - 1) }.sorted()
        assertThat(xs[0]).isWithin(5f).of(stripCenterX - pitchPx * 0.5f)
        assertThat(xs[1]).isWithin(5f).of(stripCenterX + pitchPx * 0.5f)
    }

    @Test
    fun tracker_twoLaneHalfDeadLockDuringDiscovery_evictsDeadSlotAndRelocksBothLeds() {
        val tracker = OpticalStripTracker()
        val w = 360
        val h = 640
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        val cy = 260f

        fun makeFrame(ledXs: FloatArray, on: Boolean): LuminanceFrame {
            val buf = ByteArray(w * h) { 8 }
            if (on) {
                for (lx in ledXs) {
                    paintSingleLed(buf, w, h, cx = lx, cy = cy, radiusPx = 3.5f, boost = 225f)
                }
            }
            return LuminanceFrame(
                width = w,
                height = h,
                rowStride = w,
                pixelStride = 1,
                rotationDegrees = 0,
                timestampNs = ts,
                yPlane = buf,
            ).also { ts += framePeriodNs }
        }

        // Pre-lock tracker onto 2 lanes at [95, 125].
        tracker.setExpectedLaneCount(2)
        repeat(4) { tracker.detect(makeFrame(floatArrayOf(95f, 125f), on = false)) }
        val initial = tracker.detect(makeFrame(floatArrayOf(95f, 125f), on = true))
        assertThat(initial).isInstanceOf(BlobDetectionResult.Locked::class.java)

        // Now move the actual strip so LED 0 is at 125 (still inside old Slot 1) and LED 1 is at
        // 155, while old Slot 0 at 95 sits in empty black space. Flash discovery cycles:
        // tracker must snap/evict and align BOTH slots onto [125, 155]!
        var latest: BlobDetectionResult = BlobDetectionResult.NotDetected
        repeat(10) {
            repeat(3) { latest = tracker.detect(makeFrame(floatArrayOf(125f, 155f), on = false)) }
            repeat(3) { latest = tracker.detect(makeFrame(floatArrayOf(125f, 155f), on = true)) }
        }

        assertThat(latest).isInstanceOf(BlobDetectionResult.Locked::class.java)
        val locked = latest as BlobDetectionResult.Locked
        assertThat(locked.regions).hasSize(2)
        val xs = locked.regions.map { it.center.x * (w - 1) }.sorted()
        assertThat(xs[0]).isWithin(5f).of(125f)
        assertThat(xs[1]).isWithin(5f).of(155f)
    }

    private fun paintSingleLed(
        buffer: ByteArray,
        width: Int,
        height: Int,
        cx: Float,
        cy: Float,
        radiusPx: Float,
        boost: Float,
    ) {
        val rInt = (radiusPx * 1.6f).toInt().coerceAtLeast(3)
        val sigmaSq = (radiusPx * 0.7f) * (radiusPx * 0.7f)
        val x0 = (cx.toInt() - rInt).coerceAtLeast(0)
        val x1 = (cx.toInt() + rInt).coerceAtMost(width - 1)
        val y0 = (cy.toInt() - rInt).coerceAtLeast(0)
        val y1 = (cy.toInt() + rInt).coerceAtMost(height - 1)
        for (y in y0..y1) {
            val ry = y - cy
            val row = y * width
            for (x in x0..x1) {
                val rx = x - cx
                val dSq = rx * rx + ry * ry
                if (dSq <= rInt * rInt) {
                    val falloff = kotlin.math.exp((-dSq / (2f * sigmaSq)).toDouble()).toFloat()
                    val idx = row + x
                    val cur = buffer[idx].toInt() and 0xFF
                    buffer[idx] = (cur + (boost * falloff).toInt()).coerceIn(0, 255).toByte()
                }
            }
        }
    }

    // ------------------------------------------------------------------------
    // Synthetic 1D 4-LED Strip Renderer Helpers
    // ------------------------------------------------------------------------

    private fun paintGrouped1DStrip(
        buffer: ByteArray,
        width: Int,
        height: Int,
        centerX: Float,
        centerY: Float,
        angleRad: Float,
        ledStepPx: Float,
        laneHighs: BooleanArray,
        blobLeds: Int,
        gapLeds: Int,
        ledRadiusPx: Float,
        highBoost: Float,
        lowBoost: Float,
    ) {
        val dx = cos(angleRad)
        val dy = sin(angleRad)
        val laneCount = laneHighs.size
        val stride = blobLeds + gapLeds
        val totalLeds = laneCount * blobLeds + (laneCount - 1) * gapLeds
        val centerLed = (totalLeds - 1) * 0.5f
        val rInt = (ledRadiusPx * 1.6f).toInt().coerceAtLeast(3)
        val sigmaSq = (ledRadiusPx * 0.7f) * (ledRadiusPx * 0.7f)

        for (lane in 0 until laneCount) {
            val boost = if (laneHighs[lane]) highBoost else lowBoost
            if (boost <= 0f) continue
            val firstLed = lane * stride
            for (k in 0 until blobLeds) {
                val ledIdx = firstLed + k
                val u = (ledIdx - centerLed) * ledStepPx
                val cx = centerX + dx * u
                val cy = centerY + dy * u

                val x0 = (cx.toInt() - rInt).coerceAtLeast(0)
                val x1 = (cx.toInt() + rInt).coerceAtMost(width - 1)
                val y0 = (cy.toInt() - rInt).coerceAtLeast(0)
                val y1 = (cy.toInt() + rInt).coerceAtMost(height - 1)

                for (y in y0..y1) {
                    val ry = y - cy
                    val row = y * width
                    for (x in x0..x1) {
                        val rx = x - cx
                        val dSq = rx * rx + ry * ry
                        if (dSq <= rInt * rInt) {
                            val falloff = kotlin.math.exp((-dSq / (2f * sigmaSq)).toDouble()).toFloat()
                            val idx = row + x
                            val cur = buffer[idx].toInt() and 0xFF
                            val next = (cur + (boost * falloff).toInt()).coerceIn(0, 255)
                            buffer[idx] = next.toByte()
                        }
                    }
                }
            }
        }
    }

    private fun buildClutteredRoomScene(width: Int, height: Int, bgValue: Int): ByteArray {
        val buf = ByteArray(width * height) { bgValue.toByte() }
        for (y in 20..110) {
            for (x in 15..140) {
                buf[y * width + x] = 225.toByte()
            }
        }
        for (y in 360..440) {
            for (x in 260..340) {
                val dx = x - 300
                val dy = y - 400
                if (dx * dx + dy * dy <= 28 * 28) {
                    buf[y * width + x] = 240.toByte()
                }
            }
        }
        return buf
    }

    private fun paintPaired1DStrip(
        buffer: ByteArray,
        width: Int,
        height: Int,
        centerX: Float,
        centerY: Float,
        angleRad: Float,
        halfLengthPx: Float,
        perspectiveC: Float,
        slotHighs: BooleanArray,
        ledRadiusPx: Float,
        ledBoost: FloatArray,
        lowBoost: FloatArray? = null,
        highRadiusPx: Float = ledRadiusPx,
    ) {
        val dx = cos(angleRad)
        val dy = sin(angleRad)
        // 4 blobs of 2 LEDs with 1-LED gaps = 3 pitches of 3 LED steps -> half-span = 4.5 LED steps -> half-pair = 0.5 / 4.5 = 1/9
        val halfPairOffsetS = 1f / 9f

        for (i in 0 until 4) {
            val isHigh = slotHighs[i]
            val boost = if (isHigh) ledBoost[i] else (lowBoost?.get(i) ?: 0f)
            if (boost <= 0f) continue
            val radius = if (isHigh) highRadiusPx else ledRadiusPx
            val rInt = (radius * 1.6f).toInt().coerceAtLeast(3)
            val sigmaSq = (radius * 0.7f) * (radius * 0.7f)

            val sCenter = (2 * i - 3) / 3f
            for (side in -1..1 step 2) {
                val s = sCenter + side * halfPairOffsetS
                val u = (halfLengthPx * s) / (1f + perspectiveC * s)
                val cx = centerX + dx * u
                val cy = centerY + dy * u

                val x0 = (cx.toInt() - rInt).coerceAtLeast(0)
                val x1 = (cx.toInt() + rInt).coerceAtMost(width - 1)
                val y0 = (cy.toInt() - rInt).coerceAtLeast(0)
                val y1 = (cy.toInt() + rInt).coerceAtMost(height - 1)

                for (y in y0..y1) {
                    val ry = y - cy
                    val row = y * width
                    for (x in x0..x1) {
                        val rx = x - cx
                        val dSq = rx * rx + ry * ry
                        if (dSq <= rInt * rInt) {
                            val falloff = kotlin.math.exp((-dSq / (2f * sigmaSq)).toDouble()).toFloat()
                            val idx = row + x
                            val cur = buffer[idx].toInt() and 0xFF
                            val next = (cur + (boost * falloff).toInt()).coerceIn(0, 255)
                            buffer[idx] = next.toByte()
                        }
                    }
                }
            }
        }
    }

    private fun paint1DStrip(
        buffer: ByteArray,
        width: Int,
        height: Int,
        centerX: Float,
        centerY: Float,
        angleRad: Float,
        halfLengthPx: Float,
        perspectiveC: Float,
        slotHighs: BooleanArray,
        ledRadiusPx: Float,
        ledBoost: FloatArray,
        lowBoost: FloatArray? = null,
        highRadiusPx: Float = ledRadiusPx,
    ) {
        val dx = cos(angleRad)
        val dy = sin(angleRad)
        val count = slotHighs.size
        val last = (count - 1).coerceAtLeast(1)

        for (i in 0 until count) {
            val isHigh = slotHighs[i]
            val boost = if (isHigh) ledBoost[i] else (lowBoost?.get(i) ?: 0f)
            if (boost <= 0f) continue
            val radius = if (isHigh) highRadiusPx else ledRadiusPx
            val rInt = (radius * 1.6f).toInt().coerceAtLeast(3)
            val sigmaSq = (radius * 0.7f) * (radius * 0.7f)

            val s = (2 * i - last) / last.toFloat()
            val u = (halfLengthPx * s) / (1f + perspectiveC * s)
            val cx = centerX + dx * u
            val cy = centerY + dy * u

            val x0 = (cx.toInt() - rInt).coerceAtLeast(0)
            val x1 = (cx.toInt() + rInt).coerceAtMost(width - 1)
            val y0 = (cy.toInt() - rInt).coerceAtLeast(0)
            val y1 = (cy.toInt() + rInt).coerceAtMost(height - 1)

            for (y in y0..y1) {
                val ry = y - cy
                val row = y * width
                for (x in x0..x1) {
                    val rx = x - cx
                    val dSq = rx * rx + ry * ry
                    if (dSq <= rInt * rInt) {
                        val falloff = kotlin.math.exp((-dSq / (2f * sigmaSq)).toDouble()).toFloat()
                        val idx = row + x
                        val cur = buffer[idx].toInt() and 0xFF
                        val next = (cur + (boost * falloff).toInt()).coerceIn(0, 255)
                        buffer[idx] = next.toByte()
                    }
                }
            }
        }
    }

    @Test
    fun crosstalkEstimatorAndDeconvolution_suppressDiffuserBleedWithoutTouchingBareStrips() {
        // Bare separated LEDs (valley <= 0.30) -> alpha = 0f (exact no-op)
        assertThat(OpticalReceiverPipeline.estimateDiffuserCrosstalkAlpha(0.05f)).isEqualTo(0f)
        assertThat(OpticalReceiverPipeline.estimateDiffuserCrosstalkAlpha(0.30f)).isEqualTo(0f)

        // Heavy diffuser bar (valley = 0.75) -> positive bounded alpha in (0, 0.20]
        val alpha = OpticalReceiverPipeline.estimateDiffuserCrosstalkAlpha(0.75f)
        assertThat(alpha).isGreaterThan(0.12f)
        assertThat(alpha).isAtMost(0.20f)

        // HIGH-LOW-HIGH pattern with diffuser bleed lifting center LOW lane from 0.05 to 0.36
        val src = floatArrayOf(0.85f, 0.36f, 0.85f, 0.08f)
        val dst = FloatArray(4)
        OpticalReceiverPipeline.deconvolveAdjacentLanes(src, dst, laneCount = 4, alpha = alpha)
        // Center LOW lane drops well below 0.15 while lit neighbors stay strong
        assertThat(dst[1]).isLessThan(0.14f)
        assertThat(dst[0]).isGreaterThan(0.70f)
        assertThat(dst[2]).isGreaterThan(0.70f)
    }

    @Test
    fun tracker_heavilyDiffusedTwoLaneBarWithOpticalBleed_decodesMinimumEnvelope() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        // 14-byte minimum payload + 2-byte Fletcher-16 LE frame
        val minPayload = byteArrayOf(
            0x02, 0x01, 0x78, 0x56, 0x34, 0x12,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        )
        val minBurst = OpticalProtocol.encodeFrameBytes(minPayload)

        val w = 360
        val h = 640
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L
        val baseScene = ByteArray(w * h) { 10.toByte() }

        // 2-lane strip with pitch = 36 px (halfLength = 18 px) blurred through a thick opal diffuser
        // (highRadius = 21 px -> sigma = 14.7 px -> adjacent lane gets ~30% Gaussian bleed AND
        // the midpoint glows at ~75% of peak, merging both lanes into a single continuous diffused bar!).
        fun renderDiffused(slotHighs: BooleanArray) {
            val yPlane = baseScene.copyOf()
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = 180f,
                centerY = 300f,
                angleRad = 0.08f,
                halfLengthPx = 18f,
                perspectiveC = 0f,
                slotHighs = slotHighs,
                ledRadiusPx = 14f,
                highRadiusPx = 21f,
                ledBoost = floatArrayOf(155f, 150f),
                lowBoost = floatArrayOf(22f, 22f),
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = yPlane,
                ),
            )
            ts += framePeriodNs
        }

        // Idle LOW pre-burst frames
        repeat(6) { renderDiffused(booleanArrayOf(false, false)) }

        // Feed full Discovery v5 (0x51 = 2 lanes) + 2-lane parallel payload
        feedParallelBurstFrames(
            startTs = ts,
            framePeriodNs = framePeriodNs,
            laneCount = 2,
            payloadBytes = minBurst,
            reversed = false,
            renderAllSlots = ::renderDiffused,
        )

        val state = pipeline.state.value
        com.google.common.truth.Truth.assertWithMessage("logs:\n${logs.joinToString("\n")}")
            .that(state.status)
            .isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.lastCapturedPacket?.payloadBytes).isEqualTo(minPayload)
    }

    @Test
    fun manualLaneCountMode_1x_holdsAcrossLongDarkPauseAndLargeShiftWhileIgnoringStaticDistractor() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        pipeline.setLaneCountMode(LaneCountMode.LANES_1)
        assertThat(pipeline.state.value.laneCountMode).isEqualTo(LaneCountMode.LANES_1)
        // Manual lane count must survive reset / debug clear.
        pipeline.clearDebugHistory()
        assertThat(pipeline.state.value.laneCountMode).isEqualTo(LaneCountMode.LANES_1)

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        var ledX = 140f
        var ledY = 200f
        val staticX = 174f // 34 px away from initial LED position
        val staticY = 200f

        val baseScene = ByteArray(w * h) { 10 }
        paintSingleLed(baseScene, w, h, cx = staticX, cy = staticY, radiusPx = 7.0f, boost = 245f)

        var everJumpedToStatic = false

        fun feedFrame(isHigh: Boolean) {
            val buf = baseScene.copyOf()
            if (isHigh) {
                paintSingleLed(buf, w, h, cx = ledX, cy = ledY, radiusPx = 6.5f, boost = 190f)
            }
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = buf,
                ),
            )
            val s = pipeline.state.value
            if (s.trackingStatus == TrackingStatus.LOCKED) {
                val cxPx = s.regions[0].center.x * (w - 1)
                val cyPx = s.regions[0].center.y * (h - 1)
                val distToStatic = hypot((cxPx - staticX).toDouble(), (cyPx - staticY).toDouble())
                val distToLed = hypot((cxPx - ledX).toDouble(), (cyPx - ledY).toDouble())
                if (distToStatic < 14.0 && distToStatic < distToLed) {
                    everJumpedToStatic = true
                }
            }
            ts += framePeriodNs
        }

        fun feedMonoBurst() {
            val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
            val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_1)
            val payLevels = FourBFiveB.encodeMonochromeLevels(goldenBurst)
            val discStart = ts
            val discEnd = discStart + discLevels.size * cellNs
            val payStart = discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
            val payEnd = payStart + payLevels.size * cellNs
            while (ts < payEnd + DiscoveryProtocol.TRAILING_PAUSE_NS) {
                val high = when {
                    ts < discEnd -> discLevels[((ts - discStart) / cellNs).toInt().coerceIn(0, discLevels.lastIndex)]
                    ts < payStart -> false
                    ts < payEnd -> payLevels[((ts - payStart) / cellNs).toInt().coerceIn(0, payLevels.lastIndex)]
                    else -> false
                }
                feedFrame(high)
            }
        }

        // Static warmup: must not lock onto the bright static distractor.
        repeat(10) { feedFrame(false) }
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)

        // Burst #1 at (140, 200) -> locks 1-lane and captures.
        feedMonoBurst()
        assertThat(pipeline.state.value.captureSequence).isEqualTo(1L)
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.LOCKED)
        assertThat(pipeline.state.value.regions).hasSize(1)

        // Stay completely dark (LED OFF) for 3.0 seconds (180 frames at 60fps — well beyond 1.4s/2.5s).
        var stayedLockedDuringDarkPause = true
        repeat(180) {
            feedFrame(false)
            if (pipeline.state.value.trackingStatus != TrackingStatus.LOCKED) {
                stayedLockedDuringDarkPause = false
            }
        }
        assertThat(stayedLockedDuringDarkPause).isTrue()
        assertThat(everJumpedToStatic).isFalse()

        // While LED was OFF, move camera so LED reappears 150px away at (260, 290).
        ledX = 260f
        ledY = 290f

        // Burst #2 at the new location -> re-anchors immediately and captures cleanly.
        feedMonoBurst()
        val finalState = pipeline.state.value
        com.google.common.truth.Truth.assertWithMessage("logs:\n${logs.joinToString("\n")}")
            .that(finalState.captureSequence).isEqualTo(2L)
        assertThat(finalState.trackingStatus).isEqualTo(TrackingStatus.LOCKED)
        assertThat(finalState.regions).hasSize(1)
        assertThat(finalState.regions[0].center.x * (w - 1)).isWithin(16f).of(ledX)
        assertThat(finalState.regions[0].center.y * (h - 1)).isWithin(16f).of(ledY)
        assertThat(finalState.lastCapturedPacket?.payloadBytes).isEqualTo(goldenPayload)
        assertThat(everJumpedToStatic).isFalse()
    }

    @Test
    fun manualLaneCountMode_1x_largeHandheldJumpsDuringPayloadDarkCells_tracksAndDecodesCleanly() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )
        pipeline.setLaneCountMode(LaneCountMode.LANES_1)

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        var ledX = 110f
        var ledY = 180f

        fun feedFrame(isHigh: Boolean) {
            val buf = ByteArray(w * h) { 10 }
            if (isHigh) {
                paintSingleLed(buf, w, h, cx = ledX, cy = ledY, radiusPx = 6.5f, boost = 195f)
            }
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = buf,
                ),
            )
            ts += framePeriodNs
        }

        repeat(6) { feedFrame(false) }

        val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
        val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_1)
        val payLevels = FourBFiveB.encodeMonochromeLevels(goldenBurst)
        val discStart = ts
        val discEnd = discStart + discLevels.size * cellNs
        val payStart = discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
        val payEnd = payStart + payLevels.size * cellNs

        var appliedHandoverJump = false
        var appliedMidPayloadJump = false
        while (ts < payEnd + DiscoveryProtocol.TRAILING_PAUSE_NS) {
            val high = when {
                ts < discEnd -> discLevels[((ts - discStart) / cellNs).toInt().coerceIn(0, discLevels.lastIndex)]
                ts < payStart -> false
                ts < payEnd -> payLevels[((ts - payStart) / cellNs).toInt().coerceIn(0, payLevels.lastIndex)]
                else -> false
            }
            // Apply a 55px sudden shift while LED is OFF during handover, and another 60px shift
            // on a dark cell mid-payload (with zero gyro aid!).
            if (!appliedHandoverJump && ts >= discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS / 2) {
                ledX += 55f
                ledY += 25f
                appliedHandoverJump = true
            }
            if (!appliedMidPayloadJump && ts >= payStart + (payEnd - payStart) / 2 && !high) {
                ledX += 48f
                ledY += 36f
                appliedMidPayloadJump = true
            }
            // Add continuous handheld drift on every frame.
            ledX = (ledX + 0.35f).coerceIn(40f, w - 40f)
            ledY = (ledY + 0.20f).coerceIn(40f, h - 40f)
            feedFrame(high)
        }

        val state = pipeline.state.value
        com.google.common.truth.Truth.assertWithMessage("logs:\n${logs.joinToString("\n")}")
            .that(state.status)
            .isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.trackingStatus).isEqualTo(TrackingStatus.LOCKED)
        assertThat(state.lastCapturedPacket?.linkCrcValid).isTrue()
        assertThat(state.lastCapturedPacket?.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun manualLaneCountMode_2x_acquiresBareTwoPeakStripImmediatelyOnFirstFlashAndDecodes() {
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )
        pipeline.setLaneCountMode(LaneCountMode.LANES_2)

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        fun renderTwoSlots(slotHighs: BooleanArray) {
            val buf = ByteArray(w * h) { 10 }
            paint1DStrip(
                buffer = buf,
                width = w,
                height = h,
                centerX = 180f,
                centerY = 240f,
                angleRad = 0.05f,
                halfLengthPx = 36f,
                perspectiveC = 0f,
                slotHighs = slotHighs,
                ledRadiusPx = 5.5f,
                ledBoost = FloatArray(2) { 210f },
            )
            pipeline.onFrame(
                LuminanceFrame(
                    width = w,
                    height = h,
                    rowStride = w,
                    pixelStride = 1,
                    rotationDegrees = 0,
                    timestampNs = ts,
                    yPlane = buf,
                ),
            )
            ts += framePeriodNs
        }

        // Warmup dark frames, then a single 2-LED flash -> locks immediately as 2 slots in manual 2x!
        repeat(4) { renderTwoSlots(booleanArrayOf(false, false)) }
        renderTwoSlots(booleanArrayOf(true, true))
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.LOCKED)
        assertThat(pipeline.state.value.regions).hasSize(2)
        assertThat(pipeline.state.value.laneCountMode).isEqualTo(LaneCountMode.LANES_2)

        // Return to dark for a brief pause, then transmit full 2-lane Discovery v1 + golden payload.
        repeat(10) { renderTwoSlots(booleanArrayOf(false, false)) }
        feedParallelBurstFrames(
            startTs = ts,
            framePeriodNs = framePeriodNs,
            laneCount = 2,
            payloadBytes = goldenBurst,
            reversed = false,
            renderAllSlots = ::renderTwoSlots,
        )

        val state = pipeline.state.value
        com.google.common.truth.Truth.assertWithMessage("logs:\n${logs.joinToString("\n")}")
            .that(state.status)
            .isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_2)
        assertThat(state.lastCapturedPacket?.payloadBytes).isEqualTo(goldenPayload)
    }

    @Test
    fun manualLaneCountMode_1x_gyroFeedForwardTracksAcrossDarkFrames() {
        val tracker = OpticalStripTracker()
        tracker.setManualLaneCount(1)

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        var ledX = 120f
        val ledY = 220f

        fun makeFrame(isHigh: Boolean, gyroDxNorm: Float = 0f): LuminanceFrame {
            val buf = ByteArray(w * h) { 10 }
            if (isHigh) {
                paintSingleLed(buf, w, h, cx = ledX, cy = ledY, radiusPx = 6.5f, boost = 200f)
            }
            return LuminanceFrame(
                width = w,
                height = h,
                rowStride = w,
                pixelStride = 1,
                rotationDegrees = 0,
                timestampNs = ts,
                yPlane = buf,
                gyroShiftNormX = gyroDxNorm,
            ).also { ts += framePeriodNs }
        }

        // Acquire 1-lane lock via 2 flicker edges (OFF -> ON -> OFF).
        repeat(4) { tracker.detect(makeFrame(false)) }
        repeat(3) { tracker.detect(makeFrame(true)) }
        repeat(3) { tracker.detect(makeFrame(false)) }
        val lockedInitial = tracker.detect(makeFrame(true)) as? BlobDetectionResult.Locked
        assertThat(lockedInitial).isNotNull()
        val initialX = lockedInitial!!.regions[0].center.x * (w - 1)
        assertThat(initialX).isWithin(8f).of(ledX)

        // Turn LED OFF for 15 frames while phone rotates (gyroShiftNormX = +0.01/frame -> +54px).
        var latestLocked: BlobDetectionResult.Locked? = null
        repeat(15) {
            ledX += 0.01f * w
            latestLocked = tracker.detect(makeFrame(isHigh = false, gyroDxNorm = 0.01f)) as? BlobDetectionResult.Locked
            assertThat(latestLocked).isNotNull()
        }
        val predictedX = latestLocked!!.regions[0].center.x * (w - 1)
        assertThat(predictedX).isWithin(10f).of(ledX)
    }

    @Test
    fun manualLaneCountMode_4x_gapZeroEightLedStrip_locksAllEightPhysicalSlotsAsFourLogicalLanes() {
        val tracker = OpticalStripTracker()
        tracker.setManualLaneCount(4)

        val w = 360
        val h = 480
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        fun makeFrame(on: Boolean): LuminanceFrame {
            val yPlane = ByteArray(w * h) { 10 }
            paint1DStrip(
                buffer = yPlane,
                width = w,
                height = h,
                centerX = 180f,
                centerY = 240f,
                angleRad = 0f,
                halfLengthPx = 112f,
                perspectiveC = 0f,
                slotHighs = BooleanArray(8) { on },
                ledRadiusPx = 4.0f,
                ledBoost = FloatArray(8) { 205f },
            )
            return LuminanceFrame(
                width = w,
                height = h,
                rowStride = w,
                pixelStride = 1,
                rotationDegrees = 0,
                timestampNs = ts,
                yPlane = yPlane,
            ).also { ts += framePeriodNs }
        }

        repeat(4) { tracker.detect(makeFrame(on = false)) }
        val result = tracker.detect(makeFrame(on = true))
        assertThat(result).isInstanceOf(BlobDetectionResult.Locked::class.java)
        val locked = result as BlobDetectionResult.Locked
        // Must lock ALL 8 physical LEDs grouped into 4 logical lanes (not 4 of 8 = half the strip!)
        assertThat(locked.regions).hasSize(8)
        assertThat(locked.regions.map { it.laneIndex }).containsExactly(0, 0, 1, 1, 2, 2, 3, 3).inOrder()
    }
}
