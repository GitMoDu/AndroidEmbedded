package com.dogecoding.android_embedded.inertia.components.optical_output.protocol

import com.dogecoding.android_embedded.inertia.components.optical_output.vision.AdaptiveBrightnessTelemetry
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.BitOrderMode
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.BlobDetectionResult
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.BlobDetector
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.BlobLayoutPreset
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.BlobRegion
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.BlobRole
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.BlobSampler
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.DetectedBitDirection
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.FrameBlobSnapshot
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.LuminanceFrame
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.RoiBlobSampler
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.StripCutoutQuad
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.StubBlobDetector
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.ThresholdConfig
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.TrackingStatus
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class ReceiverStatus {
    DISARMED,
    ARMED,
    SIGNAL_DETECTED,
    RECEIVING,
    CAPTURED,
    ERROR,
}

enum class ScannerEventKind {
    PACKET_READ_OK,
    CRC_FAILED,
    FRAME_FAILED,
    TRACKING_LOST,
}

data class ScannerNotificationEvent(
    val id: Long,
    val kind: ScannerEventKind,
    val title: String,
    val detail: String,
    val timestampMs: Long,
)

data class LaneDebugSnapshot(
    val direction: DetectedBitDirection,
    val status: ReceiverStatus = ReceiverStatus.ARMED,
    val groupsDecoded: Long = 0L,
    val bytesReceived: Int = 0,
    val expectedBytes: Int? = null,
    val recentHexBytes: List<String> = emptyList(),
    val lastError: String? = null,
)

data class OpticalDebugTelemetry(
    val frameDtMs: Float = 0f,
    val rotationDegrees: Int = 0,
    val viewportResolution: String = "",
    val uprightFrameResolution: String = "",
    val discoveryStage: DiscoveryStage = DiscoveryStage.SEEK_DISCOVERY,
    val activeProfile: OpticalProfile? = null,
    val aggregateBrightness: Float = 0f,
    val discoveryLowLevel: Float = 0f,
    val discoveryHighLevel: Float = 0f,
    val monochromeBytesReceived: Int = 0,
    val monochromeExpectedBytes: Int? = null,
    val monochromeRecentHexBytes: List<String> = emptyList(),
    val trackingStatus: TrackingStatus = TrackingStatus.SEARCHING,
    val stripAngleDeg: Float = 0f,
    val stripPitchPx: Float = 0f,
    val perspectiveC: Float = 0f,
    val litSlotCount: Int = 0,
    val adaptive: AdaptiveBrightnessTelemetry = AdaptiveBrightnessTelemetry(),
    val liveLaneMask: Int = 0,
    val parallelGroupBitCount: Int = 0,
    val parallelGroupsDecoded: Long = 0L,
    val forwardLane: LaneDebugSnapshot = LaneDebugSnapshot(DetectedBitDirection.FORWARD),
    val reversedLane: LaneDebugSnapshot = LaneDebugSnapshot(DetectedBitDirection.REVERSED),
)

data class ReceiverPipelineState(
    val status: ReceiverStatus = ReceiverStatus.ARMED,
    val discoveryStage: DiscoveryStage = DiscoveryStage.SEEK_DISCOVERY,
    val activeProfile: OpticalProfile? = null,
    val regions: List<BlobRegion> = BlobLayoutPreset.HORIZONTAL_STRIP.defaultRegions(),
    val trackingStatus: TrackingStatus = TrackingStatus.SEARCHING,
    val cutoutQuad: StripCutoutQuad? = null,
    val bitOrderMode: BitOrderMode = BitOrderMode.AUTO,
    val activeDirection: DetectedBitDirection? = null,
    val latestSnapshot: FrameBlobSnapshot? = null,
    val clockTicksObserved: Long = 0L,
    val bytesReceivedInBurst: Int = 0,
    val expectedBytesInBurst: Int? = null,
    val captureSequence: Long = 0L,
    val lastCapturedPacket: CapturedOpticalPacket? = null,
    val captureHistory: List<CapturedOpticalPacket> = emptyList(),
    val lastError: String? = null,
    val debug: OpticalDebugTelemetry = OpticalDebugTelemetry(),
)

/**
 * Coordinates the per-frame optical demodulation pipeline on the camera analysis thread, gated
 * behind mandatory **Discovery v1** (`50,000 µs/cell`, 20 Hz, Direct NRZ + DC-balanced 4B/5B):
 *
 * 1. `LuminanceFrame -> OpticalStripTracker (1D N-blob strip tracking) -> RoiBlobSampler (N-lane ROIs)`
 * 2. **Mandatory Discovery v1 ([FourBFiveBDecoder])** on aggregate brightness across
 *    participating blobs: `1 0 1 0 1 1 0` (7 cells = 350 ms) → 5-cell balanced 4B/5B Profile nibble
 *    (`0x00..0x06` mono `1..64` regions, `0x08..0x0E` RGB `1..64` regions) → 100 ms LOW handover.
 *    RGB discovery HIGH cells cycle `W(7), Y(6), C(3), M(5), G(2), R(4), B(1)` for per-region
 *    8-color calibration via [RgbPrototypeDemapper].
 * 3. **Payload Dispatch** (100 ms after final profile cell ends):
 *    - **1-Lane (`0x00`):** shared [FourBFiveBDecoder] → [OpticalPacketFramer] (`T`-terminated
 *      `[Opaque Payload][Fletcher-16 LE]`).
 *    - **Parallel / RGB:** [ParallelLaneDecoder] decodes `S` independent Direct-NRZ 4B/5B
 *      streams nibble-per-stream into [OpticalPacketFramer] in BOTH strip orientations (`Forward`
 *      and `Reversed`), accepting only contiguous `T`-terminated, Fletcher-16-valid frames.
 */
class OpticalReceiverPipeline(
    private val blobSampler: BlobSampler = RoiBlobSampler(),
    private val blobDetector: BlobDetector = StubBlobDetector(),
    packetFramer: PacketFramer = OpticalPacketFramer(),
    private val discoveryDecoder: FourBFiveBDecoder = FourBFiveBDecoder(),
    private val parallelLaneDecoder: ParallelLaneDecoder = ParallelLaneDecoder(),
    private val clockNowEpochMs: () -> Long = { System.currentTimeMillis() },
    private val onDebugLog: ((String) -> Unit)? = null,
    private val onExposureLockRequested: ((Boolean) -> Unit)? = null,
    private val onSeekExposureHint: ((peakNorm: Float, medianNorm: Float, allowAdjust: Boolean, timestampNs: Long) -> Unit)? = null,
    private val alwaysBuildDebugTelemetry: Boolean = true,
) {
    private class CandidateDirectionFramer(
        val direction: DetectedBitDirection,
        val packetFramer: PacketFramer,
    ) {
        var channelsPerRegion: Int = 1
        var status: ReceiverStatus = ReceiverStatus.ARMED
        var groupsDecoded: Long = 0L
        var bytesReceived: Int = 0
        var expectedBytes: Int? = null
        var lastError: String? = null
        var failedInBurst: Boolean = false
        var failedDueToCrc: Boolean = false
        var captured: CapturedOpticalPacket? = null
        val recentBytes: ArrayDeque<String> = ArrayDeque(MAX_RECENT_HEX_BYTES)

        fun recordByte(value: Byte) {
            if (recentBytes.size >= MAX_RECENT_HEX_BYTES) {
                recentBytes.removeFirst()
            }
            recentBytes.addLast("%02X".format(Locale.US, value.toInt() and 0xFF))
        }

        fun reset(
            channelsPerRegion: Int = 1,
            clearRecent: Boolean = false,
        ) {
            packetFramer.reset()
            this.channelsPerRegion = channelsPerRegion
            status = ReceiverStatus.ARMED
            bytesReceived = 0
            expectedBytes = null
            lastError = null
            failedInBurst = false
            failedDueToCrc = false
            captured = null
            if (clearRecent) {
                groupsDecoded = 0L
                recentBytes.clear()
            }
        }

        fun toSnapshot(): LaneDebugSnapshot = LaneDebugSnapshot(
            direction = direction,
            status = status,
            groupsDecoded = groupsDecoded,
            bytesReceived = bytesReceived,
            expectedBytes = expectedBytes,
            recentHexBytes = recentBytes.toList(),
            lastError = lastError,
        )
    }

    private val forwardLane = CandidateDirectionFramer(
        direction = DetectedBitDirection.FORWARD,
        packetFramer = packetFramer,
    )
    private val reversedLane = CandidateDirectionFramer(
        direction = DetectedBitDirection.REVERSED,
        packetFramer = OpticalPacketFramer(),
    )

    // 1-lane (0x00) uses the exact same common Layer 1 OpticalPacketFramer.
    private val monochromeFramer: OpticalPacketFramer = OpticalPacketFramer()
    private var monoStatus: ReceiverStatus = ReceiverStatus.ARMED
    private var monoBytesReceived: Int = 0
    private var monoExpectedBytes: Int? = null
    private var monoByteTicks: Long = 0L
    private var monoPendingHighNibble: Int = -1
    private var monoLastError: String? = null
    private val monoRecentBytes: ArrayDeque<String> = ArrayDeque(MAX_RECENT_HEX_BYTES)

    // Dynamic per-slot discovery brightness calibration (seeds ParallelLaneDecoder at PayloadStarted).
    private var discLaneCapacity: Int = 4
    private var discLaneLow = FloatArray(4)
    private var discLaneHigh = FloatArray(4)
    private var discLaneHasLow = BooleanArray(4)
    private var discLaneHasHigh = BooleanArray(4)
    private var prevFrameLaneVals = FloatArray(4)
    private var prevFrameLaneCount: Int = 0
    private var prevFrameLaneTs: Long = 0L
    private var scratchLaneVals = FloatArray(4)
    private var scratchLogicalLaneVals = FloatArray(4)
    private var scratchPrevLogicalLaneVals = FloatArray(4)

    // RGB per-slot / per-region discovery prototype calibration & payload buffers.
    private var scratchSlotR = FloatArray(4)
    private var scratchSlotG = FloatArray(4)
    private var scratchSlotB = FloatArray(4)
    private var prevFrameSlotR = FloatArray(4)
    private var prevFrameSlotG = FloatArray(4)
    private var prevFrameSlotB = FloatArray(4)
    private var scratchLogicalR = FloatArray(4)
    private var scratchLogicalG = FloatArray(4)
    private var scratchLogicalB = FloatArray(4)
    private var scratchDeconvR = FloatArray(4)
    private var scratchDeconvG = FloatArray(4)
    private var scratchDeconvB = FloatArray(4)
    private var scratchRgbStreams = FloatArray(12)
    private var scratchPrevRgbStreams = FloatArray(12)
    private var rgbRingTs = LongArray(RGB_RING_CAPACITY)
    private var rgbRingSlots = IntArray(RGB_RING_CAPACITY)
    private var rgbRingR = FloatArray(RGB_RING_CAPACITY * 4)
    private var rgbRingG = FloatArray(RGB_RING_CAPACITY * 4)
    private var rgbRingB = FloatArray(RGB_RING_CAPACITY * 4)
    private var rgbRingHasCutout = BooleanArray(RGB_RING_CAPACITY)
    private var rgbRingCutoutR = FloatArray(RGB_RING_CAPACITY)
    private var rgbRingCutoutG = FloatArray(RGB_RING_CAPACITY)
    private var rgbRingCutoutB = FloatArray(RGB_RING_CAPACITY)
    private var rgbRingHead = 0
    private var rgbRingCount = 0
    private var rgbDiscoveryRingPreserved: Boolean = false
    private var discDiscoveryStartNs: Long = 0L
    private var discDescriptorEndNs: Long = 0L
    private var discPayloadStartNs: Long = 0L
    private var discPrefixCells: Int = DiscoveryProtocol.PREFIX_CELLS
    private var discHandoverLowR = FloatArray(4)
    private var discHandoverLowG = FloatArray(4)
    private var discHandoverLowB = FloatArray(4)
    private var discHandoverLowCount: Int = 0
    private var discRgbRecordedSlots: Int = 0
    private val rgbDemapper = RgbPrototypeDemapper()
    private var activeRgbUsingPrototypes: Boolean = false
    private val singleCutoutRgbOut = FloatArray(4)
    private val cutoutGridPacked = LongArray(CUTOUT_COMPACT_GRID * CUTOUT_COMPACT_GRID)

    private var pipelineLastError: String? = null
    private var pipelineStatusStickyError: Boolean = false
    private var lastAggregateBrightness: Float = 0f

    private val _state = MutableStateFlow(ReceiverPipelineState())
    val state: StateFlow<ReceiverPipelineState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<ScannerNotificationEvent>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<ScannerNotificationEvent> = _events.asSharedFlow()

    private val eventIdCounter = AtomicLong(0L)

    private fun emitEvent(kind: ScannerEventKind, title: String, detail: String) {
        _events.tryEmit(
            ScannerNotificationEvent(
                id = eventIdCounter.incrementAndGet(),
                kind = kind,
                title = title,
                detail = detail,
                timestampMs = clockNowEpochMs(),
            ),
        )
    }

    @Volatile
    private var armed: Boolean = true

    private var captureSequence: Long = 0L
    private var lastCaptureIdleActive: Boolean = false
    private var lastCapturedProfile: OpticalProfile? = null
    private var lastCapturedDirection: DetectedBitDirection? = null
    private var lockedStripProfile: OpticalProfile? = null
    private var discoveryUsingGlobalSource: Boolean = false
    private var lockedFramesCount: Int = 0
    private var lockedAggMin: Float = 1f
    private var lockedAggMax: Float = 0f
    private var handoverLockedLowSum: Float = 0f
    private var handoverLockedLowCount: Int = 0
    private var recalibrateLockedAtPayloadStart: Boolean = false
    private val cutoutGridSamples = IntArray(CUTOUT_COMPACT_GRID * CUTOUT_COMPACT_GRID)

    @Volatile
    private var manualRegions: List<BlobRegion> = _state.value.regions

    @Volatile
    private var autoTrackingEnabled: Boolean = blobDetector !is StubBlobDetector

    @Volatile
    private var bitOrderMode: BitOrderMode = BitOrderMode.AUTO

    @Volatile
    var debugLoggingEnabled: Boolean = false

    private var lastFrameTimestampNs: Long = 0L
    private var wasTrackerLocked: Boolean = false
    private var lastLockedRegions: List<BlobRegion>? = null
    private var lastLockedAngleDeg: Float = Float.NaN
    private var lastLockedPitchPx: Float = 0f
    private var lastExposureLockRequest: Boolean = false
    private var activeCrosstalkAlpha: Float = 0f
    private var seekExposureSampleCounter: Int = 0
    private val seekExposureScratch = IntArray(SEEK_EXPOSURE_SAMPLE_COUNT)
    private var scratchDeconvolvedLaneVals = FloatArray(4)

    private fun resetLockedAggregateMonitor() {
        lockedFramesCount = 0
        lockedAggMin = 1f
        lockedAggMax = 0f
    }

    private fun regionsApproximatelyEqual(
        a: List<BlobRegion>,
        b: List<BlobRegion>,
    ): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) {
            val dx = a[i].center.x - b[i].center.x
            val dy = a[i].center.y - b[i].center.y
            if (dx * dx + dy * dy > 0.0004f) return false
        }
        return true
    }

    private fun isLockedTargetSwitched(
        prev: List<BlobRegion>,
        next: List<BlobRegion>,
        prevAngleDeg: Float,
        nextAngleDeg: Float,
        prevPitchPx: Float,
        nextPitchPx: Float,
    ): Boolean {
        if (prev.size != next.size) return true
        if (prev.isEmpty()) return false
        var prevX = 0f
        var prevY = 0f
        var nextX = 0f
        var nextY = 0f
        for (i in prev.indices) {
            prevX += prev[i].center.x
            prevY += prev[i].center.y
            nextX += next[i].center.x
            nextY += next[i].center.y
        }
        val inv = 1f / prev.size
        val dx = (nextX - prevX) * inv
        val dy = (nextY - prevY) * inv
        val distSq = dx * dx + dy * dy
        if (distSq > 0.04f) return true // > 20% viewport jump -> different emitter
        if (distSq > 0.0144f) {
            // Between 12% and 20% viewport jump: distinguish handheld shake recentering on the
            // SAME strip (similar angle & pitch) from switching onto a different emitter.
            if (prevAngleDeg.isFinite() && nextAngleDeg.isFinite()) {
                var angleDelta = kotlin.math.abs(nextAngleDeg - prevAngleDeg) % 180f
                if (angleDelta > 90f) angleDelta = 180f - angleDelta
                if (angleDelta > 22f) return true
            }
            if (prevPitchPx > 1f && nextPitchPx > 1f) {
                val ratio = nextPitchPx / prevPitchPx
                if (ratio < 0.72f || ratio > 1.38f) return true
            }
        }
        return false
    }

    private fun ensureDiscoveryLaneCapacity(count: Int) {
        val target = count.coerceAtLeast(1)
        if (discLaneCapacity >= target) return
        discLaneCapacity = target
        discLaneLow = FloatArray(target)
        discLaneHigh = FloatArray(target)
        discLaneHasLow = BooleanArray(target)
        discLaneHasHigh = BooleanArray(target)
        prevFrameLaneVals = FloatArray(target)
        prevFrameLaneCount = 0
        prevFrameLaneTs = 0L
        scratchLaneVals = FloatArray(target)
        scratchLogicalLaneVals = FloatArray(target)
        scratchPrevLogicalLaneVals = FloatArray(target)
        scratchSlotR = FloatArray(target)
        scratchSlotG = FloatArray(target)
        scratchSlotB = FloatArray(target)
        prevFrameSlotR = FloatArray(target)
        prevFrameSlotG = FloatArray(target)
        prevFrameSlotB = FloatArray(target)
        scratchLogicalR = FloatArray(target)
        scratchLogicalG = FloatArray(target)
        scratchLogicalB = FloatArray(target)
        scratchDeconvR = FloatArray(target)
        scratchDeconvG = FloatArray(target)
        scratchDeconvB = FloatArray(target)
        scratchRgbStreams = FloatArray(target * DiscoveryProtocol.RGB_CHANNELS_PER_REGION)
        scratchPrevRgbStreams = FloatArray(target * DiscoveryProtocol.RGB_CHANNELS_PER_REGION)
        rgbRingR = FloatArray(RGB_RING_CAPACITY * target)
        rgbRingG = FloatArray(RGB_RING_CAPACITY * target)
        rgbRingB = FloatArray(RGB_RING_CAPACITY * target)
        discHandoverLowR = FloatArray(target)
        discHandoverLowG = FloatArray(target)
        discHandoverLowB = FloatArray(target)
        resetRgbDiscoveryBuffers()
    }

    private fun resetRgbDiscoveryBuffers() {
        rgbRingHead = 0
        rgbRingCount = 0
        rgbRingHasCutout.fill(false)
        rgbDiscoveryRingPreserved = false
        discHandoverLowR.fill(0f)
        discHandoverLowG.fill(0f)
        discHandoverLowB.fill(0f)
        discHandoverLowCount = 0
        discRgbRecordedSlots = 0
        rgbDemapper.reset()
        activeRgbUsingPrototypes = false
    }

    private fun pushRgbDiscoveryRingSample(
        timestampNs: Long,
        slotCount: Int,
        hasCutoutRgb: Boolean,
        cutoutR: Float = 0f,
        cutoutG: Float = 0f,
        cutoutB: Float = 0f,
    ) {
        if (slotCount <= 0 || slotCount > discLaneCapacity) return
        val idx = rgbRingHead
        rgbRingTs[idx] = timestampNs
        rgbRingSlots[idx] = slotCount
        val base = idx * discLaneCapacity
        System.arraycopy(scratchSlotR, 0, rgbRingR, base, slotCount)
        System.arraycopy(scratchSlotG, 0, rgbRingG, base, slotCount)
        System.arraycopy(scratchSlotB, 0, rgbRingB, base, slotCount)
        rgbRingHasCutout[idx] = hasCutoutRgb
        if (hasCutoutRgb) {
            rgbRingCutoutR[idx] = cutoutR
            rgbRingCutoutG[idx] = cutoutG
            rgbRingCutoutB[idx] = cutoutB
        }
        rgbRingHead = (idx + 1) % RGB_RING_CAPACITY
        if (rgbRingCount < RGB_RING_CAPACITY) rgbRingCount++
    }

    private fun resetDiscoveryLaneCalibration() {
        discLaneLow.fill(0f)
        discLaneHigh.fill(0f)
        discLaneHasLow.fill(false)
        discLaneHasHigh.fill(false)
        resetRgbDiscoveryBuffers()
    }

    private fun resetMonochromeState(clearRecent: Boolean = false) {
        monochromeFramer.reset()
        monoStatus = ReceiverStatus.ARMED
        monoBytesReceived = 0
        monoExpectedBytes = null
        monoPendingHighNibble = -1
        monoLastError = null
        if (clearRecent) {
            monoByteTicks = 0L
            monoRecentBytes.clear()
        }
    }

    private fun recordMonoByte(value: Byte) {
        if (monoRecentBytes.size >= MAX_RECENT_HEX_BYTES) {
            monoRecentBytes.removeFirst()
        }
        monoRecentBytes.addLast("%02X".format(Locale.US, value.toInt() and 0xFF))
    }

    private fun clearAllPartialDecodeState(
        clearRecent: Boolean = false,
        clearLockedProfile: Boolean = true,
    ) {
        discoveryDecoder.reset()
        parallelLaneDecoder.reset()
        discoveryUsingGlobalSource = false
        handoverLockedLowSum = 0f
        handoverLockedLowCount = 0
        if (clearLockedProfile) {
            lockedStripProfile = null
            blobDetector.setExpectedLaneCount(null)
        }
        resetDiscoveryLaneCalibration()
        resetMonochromeState(clearRecent = clearRecent)
        forwardLane.reset(clearRecent = clearRecent)
        reversedLane.reset(clearRecent = clearRecent)
    }

    fun setArmed(isArmed: Boolean) {
        armed = isArmed
        lastCaptureIdleActive = false
        lastCapturedProfile = null
        lastCapturedDirection = null
        clearAllPartialDecodeState(clearRecent = false)
        pipelineLastError = null
        pipelineStatusStickyError = false
        blobDetector.reset()
        blobSampler.reset()
        wasTrackerLocked = false
        lastLockedRegions = null
        prevFrameLaneTs = 0L
        prevFrameLaneCount = 0
        requestExposureLock(false)

        val trackStatus = if (autoTrackingEnabled) TrackingStatus.SEARCHING else TrackingStatus.MANUAL
        _state.update {
            it.copy(
                status = if (isArmed) ReceiverStatus.ARMED else ReceiverStatus.DISARMED,
                discoveryStage = DiscoveryStage.SEEK_DISCOVERY,
                activeProfile = null,
                regions = manualRegions,
                trackingStatus = trackStatus,
                cutoutQuad = null,
                activeDirection = null,
                bytesReceivedInBurst = 0,
                expectedBytesInBurst = null,
                lastError = null,
                lastCapturedPacket = if (isArmed) null else it.lastCapturedPacket,
                debug = it.debug.copy(
                    discoveryStage = DiscoveryStage.SEEK_DISCOVERY,
                    activeProfile = null,
                    trackingStatus = trackStatus,
                    monochromeBytesReceived = 0,
                    monochromeExpectedBytes = null,
                    parallelGroupBitCount = 0,
                    parallelGroupsDecoded = 0L,
                    forwardLane = forwardLane.toSnapshot(),
                    reversedLane = reversedLane.toSnapshot(),
                ),
            )
        }
    }

    fun clearDebugHistory() {
        clearAllPartialDecodeState(clearRecent = true)
        pipelineLastError = null
        pipelineStatusStickyError = false
        lastCaptureIdleActive = false
        lastCapturedProfile = null
        lastCapturedDirection = null
        blobDetector.reset()
        wasTrackerLocked = false
        lastLockedRegions = null
        prevFrameLaneTs = 0L
        prevFrameLaneCount = 0
        requestExposureLock(false)
        _state.update {
            it.copy(
                discoveryStage = DiscoveryStage.SEEK_DISCOVERY,
                activeProfile = null,
                regions = manualRegions,
                trackingStatus = if (autoTrackingEnabled) TrackingStatus.SEARCHING else TrackingStatus.MANUAL,
                cutoutQuad = null,
                clockTicksObserved = 0L,
                bytesReceivedInBurst = 0,
                expectedBytesInBurst = null,
                lastError = null,
                status = if (armed) ReceiverStatus.ARMED else ReceiverStatus.DISARMED,
                debug = it.debug.copy(
                    discoveryStage = DiscoveryStage.SEEK_DISCOVERY,
                    activeProfile = null,
                    monochromeBytesReceived = 0,
                    monochromeExpectedBytes = null,
                    monochromeRecentHexBytes = emptyList(),
                    parallelGroupBitCount = 0,
                    parallelGroupsDecoded = 0L,
                    forwardLane = forwardLane.toSnapshot(),
                    reversedLane = reversedLane.toSnapshot(),
                ),
            )
        }
    }

    fun setRegions(regions: List<BlobRegion>) {
        manualRegions = regions
        clearAllPartialDecodeState(clearRecent = false)
        pipelineLastError = null
        pipelineStatusStickyError = false
        blobDetector.reset()
        blobSampler.reset()
        wasTrackerLocked = false
        lastLockedRegions = null
        prevFrameLaneTs = 0L
        prevFrameLaneCount = 0
        _state.update {
            it.copy(
                discoveryStage = DiscoveryStage.SEEK_DISCOVERY,
                activeProfile = null,
                regions = regions,
                cutoutQuad = null,
                trackingStatus = if (autoTrackingEnabled) TrackingStatus.SEARCHING else TrackingStatus.MANUAL,
            )
        }
    }

    fun setAutoTrackingEnabled(enabled: Boolean) {
        autoTrackingEnabled = enabled && blobDetector !is StubBlobDetector
        clearAllPartialDecodeState(clearRecent = false)
        pipelineLastError = null
        pipelineStatusStickyError = false
        blobDetector.reset()
        wasTrackerLocked = false
        lastLockedRegions = null
        val status = if (autoTrackingEnabled) TrackingStatus.SEARCHING else TrackingStatus.MANUAL
        _state.update {
            it.copy(
                discoveryStage = DiscoveryStage.SEEK_DISCOVERY,
                activeProfile = null,
                regions = manualRegions,
                cutoutQuad = null,
                trackingStatus = status,
                debug = it.debug.copy(
                    discoveryStage = DiscoveryStage.SEEK_DISCOVERY,
                    activeProfile = null,
                    trackingStatus = status,
                ),
            )
        }
    }

    fun setAutoBrightnessEnabled(enabled: Boolean) {
        if (blobSampler is RoiBlobSampler) {
            blobSampler.autoAdaptive = enabled
            blobSampler.reset()
        }
    }

    fun setBitOrderMode(mode: BitOrderMode) {
        bitOrderMode = mode
        clearAllPartialDecodeState(clearRecent = false)
        pipelineLastError = null
        pipelineStatusStickyError = false
        _state.update {
            it.copy(
                discoveryStage = DiscoveryStage.SEEK_DISCOVERY,
                activeProfile = null,
                bitOrderMode = mode,
                activeDirection = when (mode) {
                    BitOrderMode.FORWARD -> DetectedBitDirection.FORWARD
                    BitOrderMode.REVERSED -> DetectedBitDirection.REVERSED
                    BitOrderMode.AUTO -> null
                },
            )
        }
    }

    fun setThresholdConfig(config: ThresholdConfig) {
        if (blobSampler is RoiBlobSampler) {
            blobSampler.thresholdConfig = config
        }
    }

    fun clearLastError() {
        pipelineLastError = null
        pipelineStatusStickyError = false
        monoLastError = null
        forwardLane.lastError = null
        reversedLane.lastError = null
        _state.update {
            it.copy(
                status = when {
                    !armed -> ReceiverStatus.DISARMED
                    lastCaptureIdleActive -> ReceiverStatus.CAPTURED
                    else -> ReceiverStatus.ARMED
                },
                lastError = null,
            )
        }
    }

    /**
     * Called on every camera analysis frame from the camera background executor.
     */
    fun onFrame(frame: LuminanceFrame) {
        val dtMs = if (lastFrameTimestampNs > 0L && frame.timestampNs > lastFrameTimestampNs) {
            (frame.timestampNs - lastFrameTimestampNs) / 1_000_000f
        } else {
            0f
        }
        lastFrameTimestampNs = frame.timestampNs

        // If internally paused (e.g. while a modal onboarding dialog is open), do not run
        // strip tracking or mutate active capture state.
        if (!armed) {
            requestExposureLock(false)
            val forwardSnapshot = blobSampler.sample(frame, manualRegions)
            lastAggregateBrightness = computeAggregateBrightness(forwardSnapshot)
            val debugTelemetry = if (alwaysBuildDebugTelemetry || debugLoggingEnabled) {
                buildDebugTelemetry(
                    frame = frame,
                    dtMs = dtMs,
                    trackingStatus = _state.value.trackingStatus,
                    locked = null,
                    forwardSnapshot = forwardSnapshot,
                )
            } else {
                buildLightDebugTelemetry()
            }
            _state.update {
                it.copy(
                    latestSnapshot = forwardSnapshot,
                    status = ReceiverStatus.DISARMED,
                    debug = debugTelemetry.copy(
                        activeProfile = it.activeProfile,
                        stripAngleDeg = 0f,
                        stripPitchPx = 0f,
                        perspectiveC = 0f,
                    ),
                )
            }
            return
        }

        // 1. Always keep full-frame discovery modulation listening active whenever we are seeking
        //    or reading Discovery v5 (never blind when unlocked or locked on the wrong object),
        //    and turn it off during locked payload decode to keep cutout tracking < 0.5 ms/frame.
        val stageBeforeDetect = discoveryDecoder.stage
        val shouldListenGlobalDiscovery = autoTrackingEnabled &&
            (stageBeforeDetect != DiscoveryStage.PAYLOAD_PARALLEL) &&
            (stageBeforeDetect != DiscoveryStage.PAYLOAD_MONOCHROME || discoveryUsingGlobalSource)
        blobDetector.setDiscoveryListening(shouldListenGlobalDiscovery)

        val detection: BlobDetectionResult = if (autoTrackingEnabled) {
            blobDetector.detect(frame)
        } else {
            BlobDetectionResult.NotDetected
        }

        var locked = detection as? BlobDetectionResult.Locked
        var samplingRegions = locked?.regions ?: manualRegions
        var trackingStatus = when {
            !autoTrackingEnabled -> TrackingStatus.MANUAL
            locked != null -> TrackingStatus.LOCKED
            else -> TrackingStatus.SEARCHING
        }

        if (locked != null && !wasTrackerLocked) {
            wasTrackerLocked = true
            lastLockedRegions = locked.regions
            lastLockedAngleDeg = locked.cutoutQuad.angleDegrees
            lastLockedPitchPx = locked.pitchUprightPx
            resetLockedAggregateMonitor()
            // Clear stale ROI calibration inherited from unaligned manual reticles, but NEVER
            // reset discoveryDecoder here so an active discovery burst (or Edge 0) is never dropped.
            blobSampler.reset()
            resetDiscoveryLaneCalibration()
            logLifecycle(
                String.format(
                    Locale.US,
                    "TRACK LOCKED slots=%d angle=%.1f° pitch=%.1fpx c=%.2f lit=%d",
                    locked.regions.size,
                    locked.cutoutQuad.angleDegrees,
                    locked.pitchUprightPx,
                    locked.perspectiveC,
                    locked.litSlotCount,
                ),
            )
        } else if (locked != null) {
            val prevRegions = lastLockedRegions
            val prevAngle = lastLockedAngleDeg
            val prevPitch = lastLockedPitchPx
            lastLockedRegions = locked.regions
            lastLockedAngleDeg = locked.cutoutQuad.angleDegrees
            lastLockedPitchPx = locked.pitchUprightPx
            if (prevRegions != null && isLockedTargetSwitched(
                    prev = prevRegions,
                    next = locked.regions,
                    prevAngleDeg = prevAngle,
                    nextAngleDeg = locked.cutoutQuad.angleDegrees,
                    prevPitchPx = prevPitch,
                    nextPitchPx = locked.pitchUprightPx,
                )
            ) {
                resetLockedAggregateMonitor()
                blobSampler.reset()
                resetDiscoveryLaneCalibration()
                if (discoveryDecoder.stage == DiscoveryStage.SEEK_DISCOVERY) {
                    lockedStripProfile = null
                }
                logLifecycle(
                    String.format(
                        Locale.US,
                        "TRACK SWITCHED slots=%d angle=%.1f° pitch=%.1fpx",
                        locked.regions.size,
                        locked.cutoutQuad.angleDegrees,
                        locked.pitchUprightPx,
                    ),
                )
            }
        } else if (wasTrackerLocked) {
            wasTrackerLocked = false
            lastLockedRegions = null
            lastLockedAngleDeg = Float.NaN
            lastLockedPitchPx = 0f
            resetLockedAggregateMonitor()
            // Only abort if we're in multi-lane parallel payload (which strictly needs per-lane
            // spatial tracking) or if we're idle in SEEK_DISCOVERY (clear stale strip profile so
            // pointing at a different lamp rediscovers cleanly). Never kill active TRAINING,
            // READING_DESCRIPTOR, PAYLOAD_GUARD, or PAYLOAD_MONOCHROME!
            val stage = discoveryDecoder.stage
            when (stage) {
                DiscoveryStage.PAYLOAD_PARALLEL -> {
                    val lostDetail = "Strip lost mid-transmission (${stage.label}) — reacquiring discovery"
                    clearAllPartialDecodeState(clearRecent = false, clearLockedProfile = true)
                    pipelineLastError = lostDetail
                    pipelineStatusStickyError = true
                    emitEvent(
                        kind = ScannerEventKind.TRACKING_LOST,
                        title = "Tracking Lost",
                        detail = lostDetail,
                    )
                    logLifecycle("TRACK RELEASED -> SEEK_DISCOVERY ($lostDetail)")
                }
                DiscoveryStage.SEEK_DISCOVERY -> {
                    lockedStripProfile = null
                    blobDetector.setExpectedLaneCount(null)
                    val lostDetail = "Strip lock dropped — listening for next discovery burst"
                    emitEvent(
                        kind = ScannerEventKind.TRACKING_LOST,
                        title = "Tracking Lost",
                        detail = lostDetail,
                    )
                    logLifecycle("TRACK RELEASED -> SEEK_DISCOVERY ($lostDetail)")
                }
                DiscoveryStage.TRAINING,
                DiscoveryStage.READING_DESCRIPTOR,
                DiscoveryStage.PAYLOAD_GUARD,
                DiscoveryStage.PAYLOAD_MONOCHROME,
                -> {
                    logLifecycle("TRACK RELEASED during ${stage.label} — continuing with global discovery")
                }
            }
        }

        // Feed tracked strip axis + pre-flash PCB baselines to RoiBlobSampler so bright white
        // PCBs on dark backgrounds subtract cleanly to ~0 when LEDs are OFF.
        if (blobSampler is RoiBlobSampler) {
            blobSampler.stripAxisUpright = locked?.let { it.axisDirX to it.axisDirY }
            blobSampler.slotOffBaselines = locked?.slotOffBaselines
        }

        // 2. Sample participating blobs & select Discovery v6 brightness source (always listening
        //    across the full viewport when unlocked OR when a stale lock has flat contrast).
        var forwardSnapshot = blobSampler.sample(frame, samplingRegions)
        var usedSingleCutoutRgb = false
        val lockedAggregateBrightness = if (locked != null && locked.regions.size == 1) {
            if (frame.hasColorPlanes &&
                sampleSingleLaneCutoutRgb(frame, locked.cutoutQuad, singleCutoutRgbOut)
            ) {
                usedSingleCutoutRgb = true
                singleCutoutRgbOut[3]
            } else {
                sampleSingleLaneCutoutBrightness(frame, locked.cutoutQuad)
                    ?: computeAggregateBrightness(forwardSnapshot)
            }
        } else {
            computeAggregateBrightness(forwardSnapshot)
        }
        if (locked != null) {
            lockedFramesCount++
            if (lockedFramesCount == 1) {
                lockedAggMin = lockedAggregateBrightness
                lockedAggMax = lockedAggregateBrightness
            } else {
                lockedAggMin = if (lockedAggregateBrightness < lockedAggMin) {
                    lockedAggregateBrightness
                } else {
                    lockedAggMin + (lockedAggregateBrightness - lockedAggMin) * 0.04f
                }
                lockedAggMax = if (lockedAggregateBrightness > lockedAggMax) {
                    lockedAggregateBrightness
                } else {
                    lockedAggMax + (lockedAggregateBrightness - lockedAggMax) * 0.04f
                }
            }
        }

        val globalDiscBrightness = if (autoTrackingEnabled) blobDetector.globalDiscoveryBrightness else null
        val stageNow = discoveryDecoder.stage
        val prevUsingGlobal = discoveryUsingGlobalSource
        if (stageNow == DiscoveryStage.SEEK_DISCOVERY && !discoveryDecoder.hasActiveTrainingRun) {
            val staleStaticLock = locked != null &&
                lockedFramesCount >= 12 &&
                (lockedAggMax - lockedAggMin) < 0.08f &&
                globalDiscBrightness != null
            discoveryUsingGlobalSource = autoTrackingEnabled && (locked == null || staleStaticLock)
        } else if (autoTrackingEnabled && locked == null && stageNow != DiscoveryStage.PAYLOAD_PARALLEL) {
            discoveryUsingGlobalSource = true
        }
        val discoveryBrightness = if (discoveryUsingGlobalSource) {
            globalDiscBrightness ?: if (stageNow == DiscoveryStage.SEEK_DISCOVERY) {
                0f
            } else {
                // Never inject a synthetic 0.0 dropout mid-decode if the global modulation grid
                // transiently returned null on a lock-transition frame.
                lastAggregateBrightness
            }
        } else {
            lockedAggregateBrightness
        }
        if (discoveryUsingGlobalSource != prevUsingGlobal &&
            stageNow == DiscoveryStage.SEEK_DISCOVERY &&
            !discoveryDecoder.hasActiveTrainingRun
        ) {
            // Avoid poisoning the SEEK_DISCOVERY envelope across the baseline step when switching
            // between global discovery brightness and locked ROI luminance. If switching onto a
            // newly flashing target on Cell 0 (HIGH) of Discovery v1 (`1 0 1 1 0`) — either a
            // Path-1 1-frame flash lock or a newly flickering lamp while locked on a static lamp —
            // seed the pre-flash OFF baseline (0f) at the previous frame timestamp so Cell 0's
            // 0 -> 1 rising edge is preserved as training edge #1.
            discoveryDecoder.reset()
            if (lastFrameTimestampNs > 0L && discoveryBrightness >= 0.08f) {
                discoveryDecoder.process(lastFrameTimestampNs, 0f)
            }
        }
        lastAggregateBrightness = discoveryBrightness

        var channelCount = forwardSnapshot.channels.size
        if (channelCount > 0) {
            ensureDiscoveryLaneCapacity(channelCount)
            for (i in 0 until channelCount) {
                val ch = forwardSnapshot.channels[i]
                scratchLaneVals[i] = ch.luminance
                scratchSlotR[i] = ch.red
                scratchSlotG[i] = ch.green
                scratchSlotB[i] = ch.blue
            }
            if (usedSingleCutoutRgb) {
                scratchSlotR[0] = singleCutoutRgbOut[0]
                scratchSlotG[0] = singleCutoutRgbOut[1]
                scratchSlotB[0] = singleCutoutRgbOut[2]
            }
        }

        // 3. Step mandatory Discovery v1 + shared 1-lane (0x00) Direct-NRZ 4B/5B decoder.
        var justStartedParallelPayload = false
        if (discoveryDecoder.stage != DiscoveryStage.PAYLOAD_PARALLEL) {
            // Buffer per-slot RGB samples across SEEK/TRAIN/DESC/HANDOVER so all 12 discovery
            // cells (`W, Y, C, M, G, R`, plus `B` on weight-3 profiles) + handover `000` calibrate RGB.
            // Also capture shift-invariant cutout RGB when locked on a multi-slot strip so collapsing
            // to 1-RGB at DescriptorValidated preserves exact 1-region calibration without scale mismatch.
            if (channelCount > 0 && (locked != null || !autoTrackingEnabled) &&
                discoveryDecoder.stage != DiscoveryStage.PAYLOAD_MONOCHROME
            ) {
                var ringHasCutout = usedSingleCutoutRgb
                if (!ringHasCutout && locked != null && frame.hasColorPlanes) {
                    ringHasCutout = sampleSingleLaneCutoutRgb(frame, locked.cutoutQuad, singleCutoutRgbOut)
                }
                pushRgbDiscoveryRingSample(
                    timestampNs = frame.timestampNs,
                    slotCount = channelCount,
                    hasCutoutRgb = ringHasCutout,
                    cutoutR = if (ringHasCutout) singleCutoutRgbOut[0] else 0f,
                    cutoutG = if (ringHasCutout) singleCutoutRgbOut[1] else 0f,
                    cutoutB = if (ringHasCutout) singleCutoutRgbOut[2] else 0f,
                )
            }
            when (val decodeEvent = discoveryDecoder.process(frame.timestampNs, discoveryBrightness)) {
                FourBFiveBDecodeEvent.None -> Unit

                is FourBFiveBDecodeEvent.TrainingLocked -> {
                    lastCaptureIdleActive = false
                    pipelineLastError = null
                    pipelineStatusStickyError = false
                    logLifecycle(
                        String.format(
                            Locale.US,
                            "DISCOVERY TRAINING LOCKED (%d edges, low=%.2f high=%.2f b=%.2f slots=%d global=%b)",
                            decodeEvent.edgesMatched,
                            discoveryDecoder.lowLevel,
                            discoveryDecoder.highLevel,
                            discoveryBrightness,
                            locked?.regions?.size ?: 0,
                            discoveryUsingGlobalSource,
                        ),
                    )
                }

                is FourBFiveBDecodeEvent.DelimiterLocked -> {
                    logLifecycle("DISCOVERY v${decodeEvent.version} KICK LOCKED (low=${"%.2f".format(Locale.US, discoveryDecoder.lowLevel)} high=${"%.2f".format(Locale.US, discoveryDecoder.highLevel)} global=$discoveryUsingGlobalSource)")
                }

                is FourBFiveBDecodeEvent.DescriptorValidated -> {
                    val desc = decodeEvent.descriptor
                    discDiscoveryStartNs = decodeEvent.discoveryStartNs
                    discDescriptorEndNs = decodeEvent.descriptorEndNs
                    discPayloadStartNs = decodeEvent.payloadStartNs
                    discPrefixCells = decodeEvent.prefixCells
                    lockedStripProfile = desc.profile
                    handoverLockedLowSum = 0f
                    handoverLockedLowCount = 0
                    recalibrateLockedAtPayloadStart = false
                    rgbDiscoveryRingPreserved = false
                    val prevLocked = locked
                    val reLocked = if (autoTrackingEnabled) {
                        blobDetector.onDiscoveryValidated(desc.laneCount, frame) as? BlobDetectionResult.Locked
                    } else {
                        blobDetector.setExpectedLaneCount(desc.laneCount)
                        null
                    }
                    if (reLocked != null) {
                        val regionsChanged = prevLocked == null ||
                            !regionsApproximatelyEqual(prevLocked.regions, reLocked.regions)
                        locked = reLocked
                        samplingRegions = reLocked.regions
                        trackingStatus = TrackingStatus.LOCKED
                        wasTrackerLocked = true
                        lastLockedRegions = reLocked.regions
                        lastLockedAngleDeg = reLocked.cutoutQuad.angleDegrees
                        lastLockedPitchPx = reLocked.pitchUprightPx
                        if (regionsChanged) {
                            recalibrateLockedAtPayloadStart = true
                            if (!discoveryUsingGlobalSource) {
                                discoveryDecoder.notifyHandoverBrightnessScaleChanged()
                            }
                            resetLockedAggregateMonitor()
                            blobSampler.reset()
                            val canPreserveRgbRing = desc.profile.isRgb &&
                                prevLocked != null &&
                                prevLocked.regions.size >= desc.laneCount &&
                                rgbRingCount > 0
                            if (canPreserveRgbRing) {
                                // Keep discovery rgbRing intact so collapsing e.g. 8->1 / 8->4 / 8->2
                                // still calibrates 8-color RGB prototypes from the same physical strip.
                                discLaneLow.fill(0f)
                                discLaneHigh.fill(0f)
                                discLaneHasLow.fill(false)
                                discLaneHasHigh.fill(false)
                                discHandoverLowR.fill(0f)
                                discHandoverLowG.fill(0f)
                                discHandoverLowB.fill(0f)
                                discHandoverLowCount = 0
                                discRgbRecordedSlots = 0
                                rgbDemapper.reset()
                                activeRgbUsingPrototypes = false
                                rgbDiscoveryRingPreserved = true
                            } else {
                                resetDiscoveryLaneCalibration()
                            }
                            if (blobSampler is RoiBlobSampler) {
                                blobSampler.stripAxisUpright = reLocked.axisDirX to reLocked.axisDirY
                                blobSampler.slotOffBaselines = reLocked.slotOffBaselines
                            }
                            forwardSnapshot = blobSampler.sample(frame, samplingRegions)
                            channelCount = forwardSnapshot.channels.size
                            usedSingleCutoutRgb = false
                            if (reLocked.regions.size == 1 && frame.hasColorPlanes &&
                                sampleSingleLaneCutoutRgb(frame, reLocked.cutoutQuad, singleCutoutRgbOut)
                            ) {
                                usedSingleCutoutRgb = true
                            }
                            if (channelCount > 0) {
                                ensureDiscoveryLaneCapacity(channelCount)
                                for (i in 0 until channelCount) {
                                    val ch = forwardSnapshot.channels[i]
                                    scratchLaneVals[i] = ch.luminance
                                    scratchSlotR[i] = ch.red
                                    scratchSlotG[i] = ch.green
                                    scratchSlotB[i] = ch.blue
                                }
                                if (usedSingleCutoutRgb) {
                                    scratchSlotR[0] = singleCutoutRgbOut[0]
                                    scratchSlotG[0] = singleCutoutRgbOut[1]
                                    scratchSlotB[0] = singleCutoutRgbOut[2]
                                }
                            }
                        }
                    }
                    logLifecycle(
                        String.format(
                            Locale.US,
                            "DISCOVERY v%d OK: profile=0x%X %s (%d regions, %d streams, lockedSlots=%d) — waiting %d ms handover",
                            desc.version,
                            desc.profileId,
                            desc.profile.label,
                            desc.laneCount,
                            desc.streamCount,
                            locked?.regions?.size ?: 0,
                            DiscoveryProtocol.PAYLOAD_HANDOVER_US / 1_000L,
                        ),
                    )
                }

                is FourBFiveBDecodeEvent.PayloadStarted -> {
                    val desc = decodeEvent.descriptor
                    pipelineLastError = null
                    pipelineStatusStickyError = false
                    if (desc.profile.isMonochrome) {
                        resetMonochromeState(clearRecent = false)
                        monoStatus = ReceiverStatus.SIGNAL_DETECTED
                        if ((discoveryUsingGlobalSource || recalibrateLockedAtPayloadStart) && locked != null) {
                            val lockedLow = if (handoverLockedLowCount > 0) {
                                handoverLockedLowSum / handoverLockedLowCount
                            } else {
                                lockedAggregateBrightness
                            }
                            val discContrast = (discoveryDecoder.highLevel - discoveryDecoder.lowLevel)
                                .coerceIn(0.10f, 0.20f)
                            val seededHigh = maxOf(
                                lockedLow + discContrast,
                                if (lockedAggregateBrightness >= lockedLow + 0.12f) lockedAggregateBrightness else 0f,
                            ).coerceAtMost(1f)
                            discoveryUsingGlobalSource = false
                            recalibrateLockedAtPayloadStart = false
                            discoveryDecoder.recalibrateLevels(
                                newLow = lockedLow,
                                newHigh = seededHigh,
                                currentBrightness = lockedAggregateBrightness,
                                timestampNs = frame.timestampNs,
                            )
                        }
                        logLifecycle("PAYLOAD START [v1 1-Lane Direct-NRZ 4B/5B, locked=${locked != null}]")
                    } else if (desc.profile.isRgb) {
                        val wasRecalibrating = recalibrateLockedAtPayloadStart
                        val wasPreservedRgbRing = rgbDiscoveryRingPreserved
                        discoveryUsingGlobalSource = false
                        recalibrateLockedAtPayloadStart = false
                        rgbDiscoveryRingPreserved = false
                        val regionCount = desc.laneCount
                        val streamCount = desc.streamCount
                        forwardLane.reset(
                            channelsPerRegion = DiscoveryProtocol.RGB_CHANNELS_PER_REGION,
                            clearRecent = false,
                        )
                        reversedLane.reset(
                            channelsPerRegion = DiscoveryProtocol.RGB_CHANNELS_PER_REGION,
                            clearRecent = false,
                        )
                        if (channelCount < regionCount) {
                            abortToFullDiscovery(
                                reason = "${desc.profile.label} requires $regionCount resolved optical regions, got $channelCount",
                                kind = ScannerEventKind.FRAME_FAILED,
                                title = "${desc.profile.label} Failed",
                            )
                        } else {
                            val activeXtalk = estimateDiffuserCrosstalkAlpha(locked?.interSlotValleyRatio ?: 0f)
                            activeCrosstalkAlpha = activeXtalk
                            val calibratedPrototypes = if (!wasRecalibrating || wasPreservedRgbRing) {
                                calibrateRgbPrototypesFromDiscovery(
                                    descriptor = desc,
                                    regionCount = regionCount,
                                    crosstalkAlpha = activeXtalk,
                                    preferSingleCutout = usedSingleCutoutRgb,
                                )
                            } else {
                                rgbDemapper.reset()
                                false
                            }
                            activeRgbUsingPrototypes = calibratedPrototypes

                            val initLo: FloatArray
                            val initHi: FloatArray
                            val initAwait: BooleanArray
                            if (calibratedPrototypes) {
                                initLo = FloatArray(streamCount) { 0f }
                                initHi = FloatArray(streamCount) { 1f }
                                initAwait = BooleanArray(streamCount) { false }
                            } else {
                                val fallbackLevels = resolveFallbackRgbStreamLevels(
                                    regionCount = regionCount,
                                    slotCount = channelCount,
                                    crosstalkAlpha = activeXtalk,
                                )
                                initLo = fallbackLevels.low
                                initHi = fallbackLevels.high
                                initAwait = fallbackLevels.awaitingHighCalibration
                            }

                            val usePrev = prevFrameLaneTs > 0L && prevFrameLaneCount >= regionCount
                            val prevStreams: FloatArray? = if (usePrev) {
                                buildRgbPayloadStreams(
                                    slotR = prevFrameSlotR,
                                    slotG = prevFrameSlotG,
                                    slotB = prevFrameSlotB,
                                    slotCount = prevFrameLaneCount,
                                    regionCount = regionCount,
                                    crosstalkAlpha = activeXtalk,
                                    usePrototypes = calibratedPrototypes,
                                    outStreams = scratchPrevRgbStreams,
                                )
                                scratchPrevRgbStreams
                            } else {
                                null
                            }

                            parallelLaneDecoder.start(
                                laneCount = streamCount,
                                payloadStartNs = decodeEvent.payloadStartNs,
                                initialLaneLow = initLo,
                                initialLaneHigh = initHi,
                                prevFrameTimestampNs = if (usePrev) prevFrameLaneTs else 0L,
                                prevFrameValues = prevStreams,
                                awaitingHighCalibration = initAwait,
                            )
                            justStartedParallelPayload = true
                            logLifecycle(
                                String.format(
                                    Locale.US,
                                    "PAYLOAD START [v1 %s Direct-NRZ 4B/5B] regions=%d streams=%d slots=%d proto=%b xtalk=%.2f",
                                    desc.profile.label,
                                    regionCount,
                                    streamCount,
                                    channelCount,
                                    calibratedPrototypes,
                                    activeXtalk,
                                ),
                            )
                        }
                    } else {
                        discoveryUsingGlobalSource = false
                        recalibrateLockedAtPayloadStart = false
                        activeRgbUsingPrototypes = false
                        val expectedLanes = desc.laneCount
                        forwardLane.reset(channelsPerRegion = 1, clearRecent = false)
                        reversedLane.reset(channelsPerRegion = 1, clearRecent = false)
                        if (channelCount < expectedLanes) {
                            abortToFullDiscovery(
                                reason = "${desc.profile.label} requires $expectedLanes resolved optical regions, got $channelCount",
                                kind = ScannerEventKind.FRAME_FAILED,
                                title = "${desc.profile.label} Failed",
                            )
                        } else {
                            val activeXtalk = estimateDiffuserCrosstalkAlpha(locked?.interSlotValleyRatio ?: 0f)
                            activeCrosstalkAlpha = activeXtalk
                            val initLevels = resolveInitialParallelLaneLevels(
                                laneCount = expectedLanes,
                                slotCount = channelCount,
                                crosstalkAlpha = activeXtalk,
                            )
                            val usePrev = prevFrameLaneTs > 0L && prevFrameLaneCount >= expectedLanes
                            val prevLogical: FloatArray? = if (usePrev) {
                                mapSlotsToLogicalLanes(
                                    slotVals = prevFrameLaneVals,
                                    slotCount = prevFrameLaneCount,
                                    logicalOut = scratchPrevLogicalLaneVals,
                                    laneCount = expectedLanes,
                                )
                                if (activeXtalk > 0f) {
                                    ensureDeconvolveCapacity(expectedLanes)
                                    deconvolveAdjacentLanes(
                                        src = scratchPrevLogicalLaneVals,
                                        dst = scratchDeconvolvedLaneVals,
                                        laneCount = expectedLanes,
                                        alpha = activeXtalk,
                                    )
                                    System.arraycopy(scratchDeconvolvedLaneVals, 0, scratchPrevLogicalLaneVals, 0, expectedLanes)
                                }
                                scratchPrevLogicalLaneVals
                            } else {
                                null
                            }
                            parallelLaneDecoder.start(
                                laneCount = expectedLanes,
                                payloadStartNs = decodeEvent.payloadStartNs,
                                initialLaneLow = initLevels.low,
                                initialLaneHigh = initLevels.high,
                                prevFrameTimestampNs = if (usePrev) prevFrameLaneTs else 0L,
                                prevFrameValues = prevLogical,
                                awaitingHighCalibration = initLevels.awaitingHighCalibration,
                            )
                            justStartedParallelPayload = true
                            val loStr = initLevels.low.joinToString(",") { "%.2f".format(Locale.US, it) }
                            val hiStr = initLevels.high.joinToString(",") { "%.2f".format(Locale.US, it) }
                            val awaitStr = initLevels.awaitingHighCalibration.joinToString(",") { if (it) "1" else "0" }
                            val bgStr = forwardSnapshot.channels.take(4).joinToString(",") {
                                "%.2f/%.2f".format(Locale.US, it.rawLuminance, it.backgroundLuminance)
                            }
                            logLifecycle(
                                String.format(
                                    Locale.US,
                                    "PAYLOAD START [v1 %s Direct-NRZ 4B/5B] lanes=%d slots=%d lo=[%s] hi=[%s] awaitHi=[%s] xtalk=%.2f rawBg=[%s]",
                                    desc.profile.label,
                                    expectedLanes,
                                    channelCount,
                                    loStr,
                                    hiStr,
                                    awaitStr,
                                    activeXtalk,
                                    bgStr,
                                ),
                            )
                        }
                    }
                }

                is FourBFiveBDecodeEvent.PayloadSymbol -> {
                    val sym = decodeEvent.symbol
                    if (sym in 0..15) {
                        if (monoPendingHighNibble < 0) {
                            monoPendingHighNibble = sym
                        } else {
                            val b = ((monoPendingHighNibble shl 4) or sym).toByte()
                            monoPendingHighNibble = -1
                            monoByteTicks++
                            recordMonoByte(b)
                            if (debugLoggingEnabled) {
                                logDebug(
                                    String.format(
                                        Locale.US,
                                        "1L byte#%d = 0x%02X (agg=%.3f)",
                                        monoByteTicks,
                                        b.toInt() and 0xFF,
                                        discoveryBrightness,
                                    ),
                                )
                            }
                        }
                    }
                    val captured = stepMonochromeFramer(sym)
                    if (captured != null) {
                        val displayRegions = tagRegionsWithLogicalLanes(samplingRegions, 1)
                        publishCapturedPacket(
                            frame = frame,
                            dtMs = dtMs,
                            trackingStatus = trackingStatus,
                            locked = locked,
                            samplingRegions = displayRegions,
                            forwardSnapshot = forwardSnapshot,
                            profile = OpticalProfile.LANES_1,
                            direction = null,
                            packet = captured,
                        )
                        return
                    }
                }

                is FourBFiveBDecodeEvent.Failed -> {
                    parallelLaneDecoder.reset()
                    discoveryUsingGlobalSource = false
                    handoverLockedLowSum = 0f
                    handoverLockedLowCount = 0
                    recalibrateLockedAtPayloadStart = false
                    if (!wasTrackerLocked) {
                        lockedStripProfile = null
                        blobDetector.setExpectedLaneCount(null)
                    }
                    resetDiscoveryLaneCalibration()
                    resetMonochromeState(clearRecent = false)
                    forwardLane.reset(clearRecent = false)
                    reversedLane.reset(clearRecent = false)
                    if (decodeEvent.notifyUser) {
                        lastCaptureIdleActive = false
                        pipelineLastError = decodeEvent.reason
                        pipelineStatusStickyError = true
                        emitEvent(
                            kind = if (decodeEvent.isCrcError) ScannerEventKind.CRC_FAILED else ScannerEventKind.FRAME_FAILED,
                            title = if (decodeEvent.isCrcError) "Discovery CRC Failed" else "Discovery Failed",
                            detail = decodeEvent.reason,
                        )
                    }
                    logLifecycle("DISCOVERY/DECODER FAILED -> SEEK_DISCOVERY: ${decodeEvent.reason} | ${discoveryDecoder.lastDiagTrace}")
                }
            }

            // Observe per-slot discovery levels, 8-state RGB descriptor cells, and 100 ms handover
            // LOW interior AFTER `discoveryDecoder.process()` has advanced `cellStartNs` and `stage` to
            // the cell actually containing `frame.timestampNs` (critical at 30 fps where crossing
            // frames have `timestampNs - oldCellStartNs >= 50 ms` before `process()` runs).
            val postStage = discoveryDecoder.stage
            if (postStage == DiscoveryStage.TRAINING ||
                postStage == DiscoveryStage.READING_DESCRIPTOR ||
                postStage == DiscoveryStage.PAYLOAD_GUARD
            ) {
                if (channelCount > 0 && locked != null) {
                    observeDiscoveryLaneLevels(
                        stage = postStage,
                        timestampNs = frame.timestampNs,
                        aggregateBrightness = discoveryBrightness,
                        snapshot = forwardSnapshot,
                    )
                    if (discoveryDecoder.isInHandoverInterior(frame.timestampNs)) {
                        handoverLockedLowSum += lockedAggregateBrightness
                        handoverLockedLowCount++
                    }
                } else if (channelCount > 0 && !autoTrackingEnabled) {
                    observeDiscoveryLaneLevels(
                        stage = postStage,
                        timestampNs = frame.timestampNs,
                        aggregateBrightness = discoveryBrightness,
                        snapshot = forwardSnapshot,
                    )
                }
            }
        }

        // 4. If multi-lane / RGB parallel payload is active (including on the exact PayloadStarted
        //    frame so Cell 0 is never missed), step ParallelLaneDecoder!
        if (discoveryDecoder.stage == DiscoveryStage.PAYLOAD_PARALLEL || justStartedParallelPayload) {
            val activeProfile = discoveryDecoder.activeDescriptor?.profile
            val expectedRegions = activeProfile?.laneCount ?: 0
            if (activeProfile == null || channelCount < expectedRegions) {
                abortToFullDiscovery(
                    reason = "${activeProfile?.label ?: "Parallel"} requires $expectedRegions optical regions, got $channelCount",
                    kind = ScannerEventKind.FRAME_FAILED,
                    title = "Parallel Decode Failed",
                )
            } else {
                val payloadStreamVals: FloatArray = if (activeProfile.isRgb) {
                    buildRgbPayloadStreams(
                        slotR = scratchSlotR,
                        slotG = scratchSlotG,
                        slotB = scratchSlotB,
                        slotCount = channelCount,
                        regionCount = expectedRegions,
                        crosstalkAlpha = activeCrosstalkAlpha,
                        usePrototypes = activeRgbUsingPrototypes,
                        outStreams = scratchRgbStreams,
                    )
                    scratchRgbStreams
                } else {
                    mapSlotsToLogicalLanes(
                        slotVals = scratchLaneVals,
                        slotCount = channelCount,
                        logicalOut = scratchLogicalLaneVals,
                        laneCount = expectedRegions,
                    )
                    if (activeCrosstalkAlpha > 0f && expectedRegions >= 2) {
                        ensureDeconvolveCapacity(expectedRegions)
                        deconvolveAdjacentLanes(
                            src = scratchLogicalLaneVals,
                            dst = scratchDeconvolvedLaneVals,
                            laneCount = expectedRegions,
                            alpha = activeCrosstalkAlpha,
                        )
                        scratchDeconvolvedLaneVals
                    } else {
                        scratchLogicalLaneVals
                    }
                }
                val parallelCapture = stepParallelPayload(frame, payloadStreamVals, activeProfile)
                if (parallelCapture != null) {
                    val (direction, packet) = parallelCapture
                    val displayRegions = tagRegionsWithLogicalLanes(samplingRegions, expectedRegions)
                    publishCapturedPacket(
                        frame = frame,
                        dtMs = dtMs,
                        trackingStatus = trackingStatus,
                        locked = locked,
                        samplingRegions = displayRegions,
                        forwardSnapshot = forwardSnapshot,
                        profile = activeProfile,
                        direction = direction,
                        packet = packet,
                    )
                    return
                }
            }
        }

        if (channelCount > 0) {
            for (i in 0 until channelCount) {
                prevFrameLaneVals[i] = scratchLaneVals[i]
                prevFrameSlotR[i] = scratchSlotR[i]
                prevFrameSlotG[i] = scratchSlotG[i]
                prevFrameSlotB[i] = scratchSlotB[i]
            }
            prevFrameLaneCount = channelCount
            prevFrameLaneTs = frame.timestampNs
        }

        // 5. Publish live pipeline state & AE lock request.
        val currentStage = discoveryDecoder.stage
        val currentProfile = discoveryDecoder.activeDescriptor?.profile
            ?: (if (wasTrackerLocked) lockedStripProfile else null)
            ?: if (currentStage == DiscoveryStage.SEEK_DISCOVERY && lastCaptureIdleActive) {
                lastCapturedProfile
            } else {
                null
            }
        val shouldLockAe = locked != null ||
            currentStage == DiscoveryStage.PAYLOAD_GUARD ||
            currentStage == DiscoveryStage.PAYLOAD_MONOCHROME ||
            currentStage == DiscoveryStage.PAYLOAD_PARALLEL
        requestExposureLock(shouldLockAe)
        emitSeekExposureHintIfNeeded(
            frame = frame,
            allowAdjust = !shouldLockAe &&
                currentStage == DiscoveryStage.SEEK_DISCOVERY &&
                blobDetector.globalDiscoveryBrightness == null,
        )

        val (status, activeDir, bytesRx, expectedBytes, errText) = computeHudStatus(currentStage)
        val totalTicks = maxOf(monoByteTicks, parallelLaneDecoder.groupsDecoded)
        val displayRegions = tagRegionsWithLogicalLanes(
            regions = samplingRegions,
            logicalLaneCount = currentProfile?.laneCount,
        )
        val debugTelemetry = if (alwaysBuildDebugTelemetry || debugLoggingEnabled) {
            buildDebugTelemetry(frame, dtMs, trackingStatus, locked, forwardSnapshot)
        } else {
            buildLightDebugTelemetry()
        }

        _state.update {
            it.copy(
                status = status,
                discoveryStage = currentStage,
                activeProfile = currentProfile,
                regions = displayRegions,
                trackingStatus = trackingStatus,
                cutoutQuad = locked?.cutoutQuad,
                activeDirection = activeDir,
                latestSnapshot = forwardSnapshot,
                clockTicksObserved = totalTicks,
                bytesReceivedInBurst = bytesRx,
                expectedBytesInBurst = expectedBytes,
                lastError = errText,
                debug = debugTelemetry,
            )
        }
    }

    private fun computeAggregateBrightness(snapshot: FrameBlobSnapshot): Float {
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
    internal fun sampleSingleLaneCutoutBrightness(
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
    internal fun sampleSingleLaneCutoutRgb(
        frame: LuminanceFrame,
        quad: StripCutoutQuad,
        outRgba: FloatArray,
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

    private fun observeDiscoveryLaneLevels(
        stage: DiscoveryStage,
        timestampNs: Long,
        aggregateBrightness: Float,
        snapshot: FrameBlobSnapshot,
    ) {
        val count = snapshot.channels.size
        if (count == 0) return
        ensureDiscoveryLaneCapacity(count)

        val lo = discoveryDecoder.lowLevel
        val hi = discoveryDecoder.highLevel
        val contrast = hi - lo
        val mid = (lo + hi) * 0.5f

        when (stage) {
            DiscoveryStage.TRAINING,
            DiscoveryStage.READING_DESCRIPTOR,
            -> {
                if (contrast < 0.08f) return
                val clearlyHigh = aggregateBrightness >= mid + contrast * 0.22f
                val clearlyLow = aggregateBrightness <= mid - contrast * 0.22f
                if (clearlyHigh) {
                    if (blobSampler is RoiBlobSampler && blobSampler.autoAdaptive) {
                        blobSampler.calibrateFromDiscovery(isAllOn = true, snapshot = snapshot)
                    }
                    for (i in 0 until count) {
                        val v = snapshot.channels[i].luminance
                        discLaneHigh[i] = if (discLaneHasHigh[i]) {
                            discLaneHigh[i] * 0.70f + v * 0.30f
                        } else {
                            v
                        }
                        discLaneHasHigh[i] = true
                    }
                } else if (clearlyLow) {
                    if (blobSampler is RoiBlobSampler && blobSampler.autoAdaptive) {
                        blobSampler.calibrateFromDiscovery(isAllOn = false, snapshot = snapshot)
                    }
                    for (i in 0 until count) {
                        val v = snapshot.channels[i].luminance
                        discLaneLow[i] = if (discLaneHasLow[i]) {
                            discLaneLow[i] * 0.70f + v * 0.30f
                        } else {
                            v
                        }
                        discLaneHasLow[i] = true
                    }
                }
            }

            DiscoveryStage.PAYLOAD_GUARD -> {
                if (discoveryDecoder.isInHandoverInterior(timestampNs) &&
                    (recalibrateLockedAtPayloadStart || contrast < 0.08f || aggregateBrightness <= mid)
                ) {
                    if (blobSampler is RoiBlobSampler && blobSampler.autoAdaptive) {
                        blobSampler.calibrateFromDiscovery(isAllOn = false, snapshot = snapshot)
                    }
                    for (i in 0 until count) {
                        val v = snapshot.channels[i].luminance
                        discLaneLow[i] = if (discLaneHasLow[i]) {
                            discLaneLow[i] * 0.70f + v * 0.30f
                        } else {
                            v
                        }
                        discLaneHasLow[i] = true
                    }
                    if (discHandoverLowCount == 0 || discRgbRecordedSlots == 0 || discRgbRecordedSlots == count) {
                        if (discHandoverLowCount == 0 && discRgbRecordedSlots == 0) {
                            discRgbRecordedSlots = count
                        }
                        for (i in 0 until count) {
                            discHandoverLowR[i] += scratchSlotR[i]
                            discHandoverLowG[i] += scratchSlotG[i]
                            discHandoverLowB[i] += scratchSlotB[i]
                        }
                        discHandoverLowCount++
                    }
                }
            }

            else -> Unit
        }
    }

    /**
     * Calibrates [rgbDemapper]'s per-region 8-color prototypes by back-projecting the buffered
     * per-slot RGB ring samples across all Discovery v1 cells (`W, Y, C, M, G, R`, plus `B` on
     * weight-3 profiles) and the 100 ms LOW handover (`mask = 0`).
     */
    private fun calibrateRgbPrototypesFromDiscovery(
        descriptor: DiscoveryDescriptor,
        regionCount: Int,
        crosstalkAlpha: Float,
        preferSingleCutout: Boolean = false,
    ): Boolean {
        if (regionCount <= 0 || rgbRingCount == 0) {
            rgbDemapper.reset()
            return false
        }
        val basePrefixCells = DiscoveryProtocol.SYNC_TOGGLE_CELLS + descriptor.version + 2
        val extraSyncPairs = ((discPrefixCells - basePrefixCells) / 2).coerceAtLeast(0)
        val masks = DiscoveryProtocol.encodeDiscoveryRgbMasks(
            profile = descriptor.profile,
            version = descriptor.version,
            extraSyncPairs = extraSyncPairs,
        )
        val totalCells = masks.size
        val cellPeriodNs = DiscoveryProtocol.CELL_PERIOD_NS

        var hasDiscoveryCutout = false
        var maxSlotCount = 0
        for (k in 0 until rgbRingCount) {
            val idx = (rgbRingHead - 1 - k + RGB_RING_CAPACITY) % RGB_RING_CAPACITY
            val ts = rgbRingTs[idx]
            if (ts !in discDiscoveryStartNs..discPayloadStartNs) continue
            if (ts in discDiscoveryStartNs until discDescriptorEndNs && rgbRingHasCutout[idx]) {
                hasDiscoveryCutout = true
            }
            if (rgbRingSlots[idx] >= regionCount && rgbRingSlots[idx] > maxSlotCount) {
                maxSlotCount = rgbRingSlots[idx]
            }
        }
        val useCutoutTrack = regionCount == 1 && preferSingleCutout && hasDiscoveryCutout
        if (!useCutoutTrack && maxSlotCount < regionCount) {
            rgbDemapper.reset()
            return false
        }

        val cellSumR = FloatArray(totalCells * regionCount)
        val cellSumG = FloatArray(totalCells * regionCount)
        val cellSumB = FloatArray(totalCells * regionCount)
        val cellCount = IntArray(totalCells)
        val cellFallbackDist = FloatArray(totalCells) { Float.MAX_VALUE }
        val cellFallbackR = FloatArray(totalCells * regionCount)
        val cellFallbackG = FloatArray(totalCells * regionCount)
        val cellFallbackB = FloatArray(totalCells * regionCount)

        val handoverSumR = FloatArray(regionCount)
        val handoverSumG = FloatArray(regionCount)
        val handoverSumB = FloatArray(regionCount)
        var handoverCount = 0

        val handoverInteriorStart = discDescriptorEndNs + 8_000_000L
        val handoverInteriorEnd = discPayloadStartNs - 6_000_000L

        val tmpSlotR = FloatArray(maxOf(1, maxSlotCount))
        val tmpSlotG = FloatArray(maxOf(1, maxSlotCount))
        val tmpSlotB = FloatArray(maxOf(1, maxSlotCount))
        val tmpRegR = FloatArray(regionCount)
        val tmpRegG = FloatArray(regionCount)
        val tmpRegB = FloatArray(regionCount)

        for (k in 0 until rgbRingCount) {
            val idx = (rgbRingHead - rgbRingCount + k + RGB_RING_CAPACITY) % RGB_RING_CAPACITY
            val ts = rgbRingTs[idx]
            val inDiscovery = ts in discDiscoveryStartNs until discDescriptorEndNs
            val inHandover = !inDiscovery && ts in handoverInteriorStart..handoverInteriorEnd
            if (!inDiscovery && !inHandover) continue

            if (useCutoutTrack) {
                if (!rgbRingHasCutout[idx]) continue
                tmpRegR[0] = rgbRingCutoutR[idx]
                tmpRegG[0] = rgbRingCutoutG[idx]
                tmpRegB[0] = rgbRingCutoutB[idx]
            } else {
                val sCount = rgbRingSlots[idx]
                if (sCount < regionCount || sCount > tmpSlotR.size) continue
                val ringBase = idx * discLaneCapacity
                System.arraycopy(rgbRingR, ringBase, tmpSlotR, 0, sCount)
                System.arraycopy(rgbRingG, ringBase, tmpSlotG, 0, sCount)
                System.arraycopy(rgbRingB, ringBase, tmpSlotB, 0, sCount)
                mapSlotsToLogicalLanes(tmpSlotR, sCount, tmpRegR, regionCount)
                mapSlotsToLogicalLanes(tmpSlotG, sCount, tmpRegG, regionCount)
                mapSlotsToLogicalLanes(tmpSlotB, sCount, tmpRegB, regionCount)
            }

            if (inDiscovery) {
                val rel = ts - discDiscoveryStartNs
                val cell = (rel / cellPeriodNs).toInt()
                if (cell !in 0 until totalCells) continue
                val frac = (rel % cellPeriodNs).toFloat() / cellPeriodNs.toFloat()
                val cellBase = cell * regionCount
                if (frac in 0.22f..0.78f) {
                    for (r in 0 until regionCount) {
                        cellSumR[cellBase + r] += tmpRegR[r]
                        cellSumG[cellBase + r] += tmpRegG[r]
                        cellSumB[cellBase + r] += tmpRegB[r]
                    }
                    cellCount[cell]++
                } else if (frac in 0.08f..0.92f) {
                    val dist = kotlin.math.abs(frac - 0.5f)
                    if (dist < cellFallbackDist[cell]) {
                        cellFallbackDist[cell] = dist
                        for (r in 0 until regionCount) {
                            cellFallbackR[cellBase + r] = tmpRegR[r]
                            cellFallbackG[cellBase + r] = tmpRegG[r]
                            cellFallbackB[cellBase + r] = tmpRegB[r]
                        }
                    }
                }
            } else {
                for (r in 0 until regionCount) {
                    handoverSumR[r] += tmpRegR[r]
                    handoverSumG[r] += tmpRegG[r]
                    handoverSumB[r] += tmpRegB[r]
                }
                handoverCount++
            }
        }

        val protoSumR = FloatArray(regionCount * 8)
        val protoSumG = FloatArray(regionCount * 8)
        val protoSumB = FloatArray(regionCount * 8)
        val protoCounts = IntArray(regionCount * 8)

        val regR = FloatArray(regionCount)
        val regG = FloatArray(regionCount)
        val regB = FloatArray(regionCount)
        val decR = FloatArray(regionCount)
        val decG = FloatArray(regionCount)
        val decB = FloatArray(regionCount)

        val regDarkFloor = FloatArray(regionCount) { Float.MAX_VALUE }
        val regBrightCeil = FloatArray(regionCount)
        val hasCell = BooleanArray(totalCells)
        val cellUseR = Array(totalCells) { FloatArray(regionCount) }
        val cellUseG = Array(totalCells) { FloatArray(regionCount) }
        val cellUseB = Array(totalCells) { FloatArray(regionCount) }

        for (c in 0 until totalCells) {
            val n = cellCount[c]
            val hasFallback = n == 0 && cellFallbackDist[c] < Float.MAX_VALUE
            if (n == 0 && !hasFallback) continue
            val cellBase = c * regionCount
            if (n > 0) {
                val inv = 1f / n.toFloat()
                for (r in 0 until regionCount) {
                    regR[r] = cellSumR[cellBase + r] * inv
                    regG[r] = cellSumG[cellBase + r] * inv
                    regB[r] = cellSumB[cellBase + r] * inv
                }
            } else {
                for (r in 0 until regionCount) {
                    regR[r] = cellFallbackR[cellBase + r]
                    regG[r] = cellFallbackG[cellBase + r]
                    regB[r] = cellFallbackB[cellBase + r]
                }
            }
            val useR: FloatArray
            val useG: FloatArray
            val useB: FloatArray
            if (crosstalkAlpha > 0f && regionCount >= 2) {
                deconvolveAdjacentLanes(regR, decR, regionCount, crosstalkAlpha)
                deconvolveAdjacentLanes(regG, decG, regionCount, crosstalkAlpha)
                deconvolveAdjacentLanes(regB, decB, regionCount, crosstalkAlpha)
                useR = decR; useG = decG; useB = decB
            } else {
                useR = regR; useG = regG; useB = regB
            }
            hasCell[c] = true
            System.arraycopy(useR, 0, cellUseR[c], 0, regionCount)
            System.arraycopy(useG, 0, cellUseG[c], 0, regionCount)
            System.arraycopy(useB, 0, cellUseB[c], 0, regionCount)
            val mask = masks[c]
            for (r in 0 until regionCount) {
                val p = maxOf(useR[r], useG[r], useB[r])
                if (mask == 0) {
                    if (p < regDarkFloor[r]) regDarkFloor[r] = p
                } else {
                    if (p > regBrightCeil[r]) regBrightCeil[r] = p
                }
            }
        }

        if (handoverCount > 0) {
            val inv = 1f / handoverCount.toFloat()
            for (r in 0 until regionCount) {
                regR[r] = handoverSumR[r] * inv
                regG[r] = handoverSumG[r] * inv
                regB[r] = handoverSumB[r] * inv
            }
            val useR: FloatArray
            val useG: FloatArray
            val useB: FloatArray
            if (crosstalkAlpha > 0f && regionCount >= 2) {
                deconvolveAdjacentLanes(regR, decR, regionCount, crosstalkAlpha)
                deconvolveAdjacentLanes(regG, decG, regionCount, crosstalkAlpha)
                deconvolveAdjacentLanes(regB, decB, regionCount, crosstalkAlpha)
                useR = decR; useG = decG; useB = decB
            } else {
                useR = regR; useG = regG; useB = regB
            }
            for (r in 0 until regionCount) {
                val p = maxOf(useR[r], useG[r], useB[r])
                if (p < regDarkFloor[r]) regDarkFloor[r] = p
                val idx = r * 8
                protoSumR[idx] += useR[r] * 2f
                protoSumG[idx] += useG[r] * 2f
                protoSumB[idx] += useB[r] * 2f
                protoCounts[idx] += 2
            }
        }

        for (c in 0 until totalCells) {
            if (!hasCell[c]) continue
            val mask = masks[c]
            val useR = cellUseR[c]
            val useG = cellUseG[c]
            val useB = cellUseB[c]
            for (r in 0 until regionCount) {
                val floor = if (regDarkFloor[r] < Float.MAX_VALUE) regDarkFloor[r] else 0f
                val span = (regBrightCeil[r] - floor).coerceAtLeast(0f)
                val p = maxOf(useR[r], useG[r], useB[r])
                if (span >= 0.12f) {
                    if (mask != 0 && p < floor + span * 0.25f) continue
                    if (mask == 0 && p > floor + span * 0.40f) continue
                }
                val idx = r * 8 + mask
                protoSumR[idx] += useR[r]
                protoSumG[idx] += useG[r]
                protoSumB[idx] += useB[r]
                protoCounts[idx]++
            }
        }

        return rgbDemapper.calibrate(regionCount, protoSumR, protoSumG, protoSumB, protoCounts)
    }

    /**
     * Fallback RGB stream level initializer used when per-region discovery prototypes were not
     * recorded (e.g. first burst after tracker re-locked at [FourBFiveBDecodeEvent.DescriptorValidated]).
     * Seeds LOW from handover RGB and enables `awaitingHighCalibration` fast peak capture.
     */
    private fun resolveFallbackRgbStreamLevels(
        regionCount: Int,
        slotCount: Int,
        crosstalkAlpha: Float,
    ): InitialParallelLaneLevels {
        val streamCount = regionCount * DiscoveryProtocol.RGB_CHANNELS_PER_REGION
        val outLow = FloatArray(streamCount)
        val outHigh = FloatArray(streamCount)
        val outAwait = BooleanArray(streamCount) { true }
        val discContrast = (discoveryDecoder.highLevel - discoveryDecoder.lowLevel).coerceIn(0.10f, 0.16f)

        val regLoR = FloatArray(regionCount)
        val regLoG = FloatArray(regionCount)
        val regLoB = FloatArray(regionCount)
        if (discHandoverLowCount > 0 && slotCount >= regionCount) {
            val inv = 1f / discHandoverLowCount.toFloat()
            val slotLoR = FloatArray(slotCount) { discHandoverLowR[it] * inv }
            val slotLoG = FloatArray(slotCount) { discHandoverLowG[it] * inv }
            val slotLoB = FloatArray(slotCount) { discHandoverLowB[it] * inv }
            mapSlotsToLogicalLanes(slotLoR, slotCount, regLoR, regionCount)
            mapSlotsToLogicalLanes(slotLoG, slotCount, regLoG, regionCount)
            mapSlotsToLogicalLanes(slotLoB, slotCount, regLoB, regionCount)
            if (crosstalkAlpha > 0f && regionCount >= 2) {
                val tmpR = FloatArray(regionCount)
                val tmpG = FloatArray(regionCount)
                val tmpB = FloatArray(regionCount)
                deconvolveAdjacentLanes(regLoR, tmpR, regionCount, crosstalkAlpha)
                deconvolveAdjacentLanes(regLoG, tmpG, regionCount, crosstalkAlpha)
                deconvolveAdjacentLanes(regLoB, tmpB, regionCount, crosstalkAlpha)
                System.arraycopy(tmpR, 0, regLoR, 0, regionCount)
                System.arraycopy(tmpG, 0, regLoG, 0, regionCount)
                System.arraycopy(tmpB, 0, regLoB, 0, regionCount)
            }
        }
        for (r in 0 until regionCount) {
            val base = r * 3
            outLow[base] = regLoR[r]
            outLow[base + 1] = regLoG[r]
            outLow[base + 2] = regLoB[r]
            outHigh[base] = (regLoR[r] + discContrast).coerceAtMost(1f)
            outHigh[base + 1] = (regLoG[r] + discContrast).coerceAtMost(1f)
            outHigh[base + 2] = (regLoB[r] + discContrast).coerceAtMost(1f)
        }
        return InitialParallelLaneLevels(outLow, outHigh, outAwait)
    }

    /**
     * Maps physical-slot `(R, G, B)` arrays to `3 * regionCount` logical stream values (either soft
     * 8-prototype probabilities in `[0f, 1f]` when [usePrototypes] is true, or raw deconvolved
     * per-channel values otherwise).
     */
    private fun buildRgbPayloadStreams(
        slotR: FloatArray,
        slotG: FloatArray,
        slotB: FloatArray,
        slotCount: Int,
        regionCount: Int,
        crosstalkAlpha: Float,
        usePrototypes: Boolean,
        outStreams: FloatArray,
    ) {
        mapSlotsToLogicalLanes(slotR, slotCount, scratchLogicalR, regionCount)
        mapSlotsToLogicalLanes(slotG, slotCount, scratchLogicalG, regionCount)
        mapSlotsToLogicalLanes(slotB, slotCount, scratchLogicalB, regionCount)
        val regR: FloatArray
        val regG: FloatArray
        val regB: FloatArray
        if (crosstalkAlpha > 0f && regionCount >= 2) {
            deconvolveAdjacentLanes(scratchLogicalR, scratchDeconvR, regionCount, crosstalkAlpha)
            deconvolveAdjacentLanes(scratchLogicalG, scratchDeconvG, regionCount, crosstalkAlpha)
            deconvolveAdjacentLanes(scratchLogicalB, scratchDeconvB, regionCount, crosstalkAlpha)
            regR = scratchDeconvR
            regG = scratchDeconvG
            regB = scratchDeconvB
        } else {
            regR = scratchLogicalR
            regG = scratchLogicalG
            regB = scratchLogicalB
        }
        if (usePrototypes && rgbDemapper.isCalibrated) {
            rgbDemapper.demap(regR, regG, regB, outStreams)
        } else {
            for (r in 0 until regionCount) {
                val base = r * 3
                outStreams[base] = regR[r]
                outStreams[base + 1] = regG[r]
                outStreams[base + 2] = regB[r]
            }
        }
    }

    /**
     * Maps [slotCount] sampled physical LED slots evenly into [laneCount] logical lanes.
     * When `slotCount == laneCount`, copies 1-to-1; when `slotCount > laneCount` (e.g. 4 physical
     * LEDs grouped as 2 lanes of 2 LEDs, or 8 physical LEDs grouped as 4 lanes of 2 LEDs), averages
     * each contiguous group of physical slots into its logical lane.
     */
    private fun mapSlotsToLogicalLanes(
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

    private fun tagRegionsWithLogicalLanes(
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

    private class InitialParallelLaneLevels(
        val low: FloatArray,
        val high: FloatArray,
        val awaitingHighCalibration: BooleanArray,
    )

    private fun ensureDeconvolveCapacity(laneCount: Int) {
        if (scratchDeconvolvedLaneVals.size < laneCount) {
            scratchDeconvolvedLaneVals = FloatArray(laneCount)
        }
    }

    private fun emitSeekExposureHintIfNeeded(frame: LuminanceFrame, allowAdjust: Boolean) {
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

    private fun resolveInitialParallelLaneLevels(
        laneCount: Int,
        slotCount: Int,
        crosstalkAlpha: Float = 0f,
    ): InitialParallelLaneLevels {
        val rawLow = FloatArray(laneCount)
        val rawHigh = FloatArray(laneCount)
        val outAwaitingHigh = BooleanArray(laneCount)

        val calCount = minOf(slotCount, discLaneCapacity)
        var sumLo = 0f
        var countLo = 0
        var sumHi = 0f
        var countHi = 0
        for (i in 0 until calCount) {
            if (discLaneHasLow[i]) {
                sumLo += discLaneLow[i]
                countLo++
            }
            if (discLaneHasHigh[i]) {
                sumHi += discLaneHigh[i]
                countHi++
            }
        }
        val discContrast = (discoveryDecoder.highLevel - discoveryDecoder.lowLevel).coerceAtLeast(0.10f)
        val uncalibratedSeedSpan = discContrast.coerceIn(0.10f, 0.16f)
        val fallbackLo = if (countLo > 0) sumLo / countLo else discoveryDecoder.lowLevel
        val fallbackHi = if (countHi > 0) {
            sumHi / countHi
        } else {
            (fallbackLo + uncalibratedSeedSpan).coerceAtMost(1f)
        }

        for (l in 0 until laneCount) {
            val start = (l * slotCount) / laneCount
            val end = ((l + 1) * slotCount) / laneCount
            var laneLoSum = 0f
            var laneLoCount = 0
            var laneHiSum = 0f
            var laneHiCount = 0
            for (s in start until end) {
                if (s < calCount && discLaneHasLow[s]) {
                    laneLoSum += discLaneLow[s]
                    laneLoCount++
                }
                if (s < calCount && discLaneHasHigh[s]) {
                    laneHiSum += discLaneHigh[s]
                    laneHiCount++
                }
            }
            val lo = if (laneLoCount > 0) laneLoSum / laneLoCount else fallbackLo
            val awaitingHi = (laneHiCount == 0)
            val rawHi = if (laneHiCount > 0) {
                laneHiSum / laneHiCount
            } else if (countHi > 0 && fallbackHi - lo >= 0.08f) {
                fallbackHi
            } else {
                // Seed conservatively just above minContrast when this lane has never seen a
                // locked HIGH frame (e.g. just switched from global discovery at DescriptorValidated):
                // ParallelLaneDecoder's awaitingHighCalibration fast peak capture snaps UP to
                // any true HIGH (0.20..1.00) on the very first HIGH frame.
                (lo + uncalibratedSeedSpan).coerceAtMost(1f)
            }
            val hi = if (rawHi - lo >= 0.08f) rawHi else (lo + uncalibratedSeedSpan).coerceAtMost(1f)
            rawLow[l] = lo
            rawHigh[l] = hi
            outAwaitingHigh[l] = awaitingHi
        }

        if (crosstalkAlpha > 0f && laneCount >= 2) {
            val outLow = FloatArray(laneCount)
            val outHigh = FloatArray(laneCount)
            deconvolveAdjacentLanes(rawLow, outLow, laneCount, crosstalkAlpha)
            deconvolveAdjacentLanes(rawHigh, outHigh, laneCount, crosstalkAlpha)
            for (l in 0 until laneCount) {
                if (outHigh[l] - outLow[l] < 0.08f) {
                    outHigh[l] = (outLow[l] + uncalibratedSeedSpan).coerceAtMost(1f)
                }
            }
            return InitialParallelLaneLevels(outLow, outHigh, outAwaitingHigh)
        }
        return InitialParallelLaneLevels(rawLow, rawHigh, outAwaitingHigh)
    }

    // ------------------------------------------------------------------------
    // 1-Lane (0x00) Payload Framing via Common OpticalPacketFramer
    // ------------------------------------------------------------------------

    private fun stepMonochromeFramer(symbol: Int): CapturedOpticalPacket? {
        return when (val event = monochromeFramer.onSymbol(symbol)) {
            FramerEvent.WaitingForData -> {
                monoStatus = ReceiverStatus.SIGNAL_DETECTED
                monoBytesReceived = 0
                monoExpectedBytes = null
                null
            }

            is FramerEvent.Receiving -> {
                monoStatus = ReceiverStatus.RECEIVING
                monoBytesReceived = event.bytesReceived
                monoExpectedBytes = event.expectedBytes
                monoLastError = null
                null
            }

            is FramerEvent.FrameError -> {
                abortToFullDiscovery(
                    reason = "1-Lane ${event.reason}",
                    kind = ScannerEventKind.FRAME_FAILED,
                    title = "Decode Failed",
                )
                null
            }

            is FramerEvent.PacketComplete -> {
                when (
                    val outcome = parseCommonPacket(
                        label = "1-Lane",
                        event = event,
                        profile = OpticalProfile.LANES_1,
                        direction = null,
                    )
                ) {
                    is PacketParseOutcome.Captured -> outcome.packet
                    is PacketParseOutcome.Rejected -> {
                        abortToFullDiscovery(
                            reason = outcome.reason,
                            kind = if (outcome.isCrcError) ScannerEventKind.CRC_FAILED else ScannerEventKind.FRAME_FAILED,
                            title = if (outcome.isCrcError) "CRC Failed" else "Packet Invalid",
                        )
                        null
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------------
    // Parallel / RGB Dual-Orientation Candidate Framing
    // ------------------------------------------------------------------------

    private fun stepParallelPayload(
        frame: LuminanceFrame,
        laneValues: FloatArray,
        profile: OpticalProfile,
    ): Pair<DetectedBitDirection?, CapturedOpticalPacket>? {
        val singleRegion = profile.laneCount == 1
        return when (val ev = parallelLaneDecoder.process(frame.timestampNs, laneValues)) {
            ParallelLaneEvent.None -> null

            is ParallelLaneEvent.Failed -> {
                val fwdCap = forwardLane.captured
                val revCap = reversedLane.captured
                when {
                    fwdCap != null && revCap == null -> (if (singleRegion) null else DetectedBitDirection.FORWARD) to fwdCap
                    revCap != null && fwdCap == null -> DetectedBitDirection.REVERSED to revCap
                    else -> {
                        abortToFullDiscovery(
                            reason = ev.reason,
                            kind = ScannerEventKind.FRAME_FAILED,
                            title = "${profile.label} Decode Failed",
                            diagTrace = parallelLaneDecoder.lastDiagTrace,
                        )
                        null
                    }
                }
            }

            is ParallelLaneEvent.GroupDecoded -> {
                val n = ev.nibbles
                if (debugLoggingEnabled) {
                    val previewNibs = n.take(8).joinToString(",") {
                        if (it == FourBFiveB.TERMINATE_SYMBOL) "T" else "%X".format(Locale.US, it)
                    }
                    val suffix = if (n.size > 8) ",..." else ""
                    logDebug("${profile.label} grp#${ev.groupIndex} syms=[$previewNibs$suffix]")
                }

                val mode = bitOrderMode
                val fwdEnabled = singleRegion || mode == BitOrderMode.AUTO || mode == BitOrderMode.FORWARD
                val revEnabled = !singleRegion && (mode == BitOrderMode.AUTO || mode == BitOrderMode.REVERSED)

                if (fwdEnabled && !forwardLane.failedInBurst && forwardLane.captured == null) {
                    forwardLane.groupsDecoded = ev.groupIndex
                    stepDirectionGroup(
                        lane = forwardLane,
                        symbols = n,
                        reversed = false,
                        profile = profile,
                        direction = if (singleRegion) null else DetectedBitDirection.FORWARD,
                    )
                }

                if (revEnabled && !reversedLane.failedInBurst && reversedLane.captured == null) {
                    reversedLane.groupsDecoded = ev.groupIndex
                    stepDirectionGroup(
                        lane = reversedLane,
                        symbols = n,
                        reversed = true,
                        profile = profile,
                        direction = DetectedBitDirection.REVERSED,
                    )
                }

                val fwdCap = forwardLane.captured
                val revCap = reversedLane.captured

                if (fwdCap != null && revCap != null) {
                    return if (fwdCap.rawFrameBytes.contentEquals(revCap.rawFrameBytes)) {
                        DetectedBitDirection.FORWARD to fwdCap
                    } else {
                        abortToFullDiscovery(
                            reason = "Ambiguous strip orientation: forward and reversed lanes produced differing CRC-valid packets",
                            kind = ScannerEventKind.FRAME_FAILED,
                            title = "Ambiguous Packet",
                        )
                        null
                    }
                }

                if (fwdCap != null) {
                    return (if (singleRegion) null else DetectedBitDirection.FORWARD) to fwdCap
                }
                if (revCap != null) {
                    return DetectedBitDirection.REVERSED to revCap
                }

                val fwdFailed = fwdEnabled && forwardLane.failedInBurst
                val revFailed = revEnabled && reversedLane.failedInBurst
                val allEnabledFailed = (!fwdEnabled || fwdFailed) && (!revEnabled || revFailed)

                if (allEnabledFailed) {
                    val failedLane = when {
                        fwdFailed && forwardLane.failedDueToCrc -> forwardLane
                        revFailed && reversedLane.failedDueToCrc -> reversedLane
                        fwdFailed -> forwardLane
                        else -> reversedLane
                    }
                    val reason = failedLane.lastError ?: "${profile.label} decode failed"
                    val isCrc = failedLane.failedDueToCrc
                    abortToFullDiscovery(
                        reason = reason,
                        kind = if (isCrc) ScannerEventKind.CRC_FAILED else ScannerEventKind.FRAME_FAILED,
                        title = if (isCrc) "CRC Failed" else "Decode Failed",
                    )
                }
                null
            }
        }
    }

    private fun stepDirectionGroup(
        lane: CandidateDirectionFramer,
        symbols: IntArray,
        reversed: Boolean,
        profile: OpticalProfile,
        direction: DetectedBitDirection?,
    ) {
        when (
            val event = lane.packetFramer.onGroupSymbols(
                symbols = symbols,
                reversed = reversed,
                channelsPerRegion = lane.channelsPerRegion,
                onByteAssembled = { lane.recordByte(it) },
            )
        ) {
            FramerEvent.WaitingForData -> {
                if (lane.status != ReceiverStatus.ERROR) {
                    lane.status = ReceiverStatus.ARMED
                }
                lane.bytesReceived = 0
                lane.expectedBytes = null
            }

            is FramerEvent.Receiving -> {
                lane.status = ReceiverStatus.RECEIVING
                lane.bytesReceived = event.bytesReceived
                lane.expectedBytes = event.expectedBytes
                lane.lastError = null
            }

            is FramerEvent.FrameError -> {
                lane.status = ReceiverStatus.ERROR
                lane.bytesReceived = 0
                lane.expectedBytes = null
                lane.lastError = event.reason
                lane.failedInBurst = true
                logDebug("${lane.direction.label} FRAME_ERROR: ${event.reason}")
            }

            is FramerEvent.PacketComplete -> {
                when (
                    val outcome = parseCommonPacket(
                        label = lane.direction.label,
                        event = event,
                        profile = profile,
                        direction = direction,
                    )
                ) {
                    is PacketParseOutcome.Captured -> {
                        lane.status = ReceiverStatus.CAPTURED
                        lane.bytesReceived = 0
                        lane.expectedBytes = null
                        lane.lastError = null
                        lane.captured = outcome.packet
                    }

                    is PacketParseOutcome.Rejected -> {
                        lane.status = ReceiverStatus.ERROR
                        lane.bytesReceived = 0
                        lane.expectedBytes = null
                        lane.lastError = outcome.reason
                        lane.failedInBurst = true
                        lane.failedDueToCrc = outcome.isCrcError
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------------
    // Common Packet Validator & Full Rediscovery Reset Helper
    // ------------------------------------------------------------------------

    private sealed interface PacketParseOutcome {
        data class Captured(val packet: CapturedOpticalPacket) : PacketParseOutcome
        data class Rejected(val reason: String, val isCrcError: Boolean) : PacketParseOutcome
    }

    private fun parseCommonPacket(
        label: String,
        event: FramerEvent.PacketComplete,
        profile: OpticalProfile,
        direction: DetectedBitDirection?,
    ): PacketParseOutcome {
        if (!event.linkCrcValid) {
            logDebug("$label CRC_FAIL payload=${event.payloadBytes.size} B")
            return PacketParseOutcome.Rejected(
                reason = "$label: Optical Fletcher-16 mismatch (${event.payloadBytes.size} B payload) — reacquiring discovery",
                isCrcError = true,
            )
        }

        val packet = CapturedOpticalPacket(
            payloadBytes = event.payloadBytes,
            rawFrameBytes = event.rawFrameBytes,
            profile = profile,
            direction = direction,
            linkCrcValid = true,
            capturedAtEpochMs = clockNowEpochMs(),
        )
        return PacketParseOutcome.Captured(packet)
    }

    private fun abortToFullDiscovery(
        reason: String,
        kind: ScannerEventKind,
        title: String,
        diagTrace: String? = null,
    ) {
        clearAllPartialDecodeState(clearRecent = false, clearLockedProfile = !wasTrackerLocked)
        lastCaptureIdleActive = false
        pipelineLastError = reason
        pipelineStatusStickyError = true
        emitEvent(kind = kind, title = title, detail = reason)
        val diagSuffix = if (!diagTrace.isNullOrBlank()) " | $diagTrace" else ""
        logLifecycle("ABORT -> FULL DISCOVERY ($title): $reason$diagSuffix")
    }

    private fun publishCapturedPacket(
        frame: LuminanceFrame,
        dtMs: Float,
        trackingStatus: TrackingStatus,
        locked: BlobDetectionResult.Locked?,
        samplingRegions: List<BlobRegion>,
        forwardSnapshot: FrameBlobSnapshot,
        profile: OpticalProfile,
        direction: DetectedBitDirection?,
        packet: CapturedOpticalPacket,
    ) {
        val totalTicks = maxOf(monoByteTicks, parallelLaneDecoder.groupsDecoded)
        val debugSnapshot = if (alwaysBuildDebugTelemetry || debugLoggingEnabled) {
            buildDebugTelemetry(frame, dtMs, trackingStatus, locked, forwardSnapshot)
        } else {
            buildLightDebugTelemetry()
        }

        captureSequence++
        lastCaptureIdleActive = true
        lastCapturedProfile = profile
        lastCapturedDirection = direction
        pipelineLastError = null
        pipelineStatusStickyError = false

        clearAllPartialDecodeState(clearRecent = false, clearLockedProfile = !wasTrackerLocked)
        requestExposureLock(locked != null)

        val modeTag = if (direction != null) "${profile.label} ${direction.label}" else profile.label
        emitEvent(
            kind = ScannerEventKind.PACKET_READ_OK,
            title = "Packet Read OK",
            detail = "${packet.payloadBytes.size} B • $modeTag",
        )
        logLifecycle(
            "CAPTURED #$captureSequence [$modeTag] payload=${packet.payloadBytes.size} B raw=${packet.rawFrameBytes.size} B",
        )
        _state.update {
            it.copy(
                status = ReceiverStatus.CAPTURED,
                discoveryStage = DiscoveryStage.SEEK_DISCOVERY,
                activeProfile = profile,
                regions = samplingRegions,
                trackingStatus = trackingStatus,
                cutoutQuad = locked?.cutoutQuad,
                latestSnapshot = forwardSnapshot,
                activeDirection = direction,
                clockTicksObserved = totalTicks,
                bytesReceivedInBurst = 0,
                expectedBytesInBurst = null,
                captureSequence = captureSequence,
                lastCapturedPacket = packet,
                captureHistory = listOf(packet) + it.captureHistory.take(19),
                lastError = null,
                debug = debugSnapshot.copy(
                    discoveryStage = DiscoveryStage.SEEK_DISCOVERY,
                    activeProfile = profile,
                ),
            )
        }
    }

    private data class HudStatusTuple(
        val status: ReceiverStatus,
        val activeDirection: DetectedBitDirection?,
        val bytesReceived: Int,
        val expectedBytes: Int?,
        val lastError: String?,
    )

    private fun computeHudStatus(stage: DiscoveryStage): HudStatusTuple = when (stage) {
        DiscoveryStage.SEEK_DISCOVERY -> {
            val defaultDir = when (bitOrderMode) {
                BitOrderMode.FORWARD -> DetectedBitDirection.FORWARD
                BitOrderMode.REVERSED -> DetectedBitDirection.REVERSED
                BitOrderMode.AUTO -> null
            }
            when {
                pipelineStatusStickyError -> HudStatusTuple(
                    status = ReceiverStatus.ERROR,
                    activeDirection = defaultDir,
                    bytesReceived = 0,
                    expectedBytes = null,
                    lastError = pipelineLastError,
                )
                lastCaptureIdleActive -> HudStatusTuple(
                    status = ReceiverStatus.CAPTURED,
                    activeDirection = lastCapturedDirection,
                    bytesReceived = 0,
                    expectedBytes = null,
                    lastError = pipelineLastError,
                )
                else -> HudStatusTuple(
                    status = ReceiverStatus.ARMED,
                    activeDirection = defaultDir,
                    bytesReceived = 0,
                    expectedBytes = null,
                    lastError = pipelineLastError,
                )
            }
        }

        DiscoveryStage.TRAINING,
        DiscoveryStage.READING_DESCRIPTOR,
        DiscoveryStage.PAYLOAD_GUARD,
        -> HudStatusTuple(
            status = ReceiverStatus.SIGNAL_DETECTED,
            activeDirection = null,
            bytesReceived = 0,
            expectedBytes = null,
            lastError = null,
        )

        DiscoveryStage.PAYLOAD_MONOCHROME -> HudStatusTuple(
            status = if (monoStatus == ReceiverStatus.RECEIVING) ReceiverStatus.RECEIVING else ReceiverStatus.SIGNAL_DETECTED,
            activeDirection = null,
            bytesReceived = monoBytesReceived,
            expectedBytes = monoExpectedBytes,
            lastError = monoLastError,
        )

        DiscoveryStage.PAYLOAD_PARALLEL -> {
            val singleRegion = discoveryDecoder.activeDescriptor?.profile?.laneCount == 1
            val primaryLane = if (singleRegion) forwardLane else selectPrimaryLane(bitOrderMode)
            val effectiveDirection = if (singleRegion) {
                null
            } else {
                when (bitOrderMode) {
                    BitOrderMode.FORWARD -> DetectedBitDirection.FORWARD
                    BitOrderMode.REVERSED -> DetectedBitDirection.REVERSED
                    BitOrderMode.AUTO -> when (primaryLane.status) {
                        ReceiverStatus.SIGNAL_DETECTED,
                        ReceiverStatus.RECEIVING,
                        ReceiverStatus.CAPTURED,
                        -> primaryLane.direction
                        else -> null
                    }
                }
            }
            val effectiveStatus = if (primaryLane.status == ReceiverStatus.RECEIVING) {
                ReceiverStatus.RECEIVING
            } else {
                ReceiverStatus.SIGNAL_DETECTED
            }
            HudStatusTuple(
                status = effectiveStatus,
                activeDirection = effectiveDirection,
                bytesReceived = primaryLane.bytesReceived,
                expectedBytes = primaryLane.expectedBytes,
                lastError = primaryLane.lastError,
            )
        }
    }

    private fun requestExposureLock(locked: Boolean) {
        if (lastExposureLockRequest != locked) {
            lastExposureLockRequest = locked
            onExposureLockRequested?.invoke(locked)
        }
    }

    private fun selectPrimaryLane(mode: BitOrderMode): CandidateDirectionFramer = when (mode) {
        BitOrderMode.FORWARD -> forwardLane
        BitOrderMode.REVERSED -> reversedLane
        BitOrderMode.AUTO -> {
            val fwdPriority = lanePriority(forwardLane.status)
            val revPriority = lanePriority(reversedLane.status)
            when {
                fwdPriority > revPriority -> forwardLane
                revPriority > fwdPriority -> reversedLane
                forwardLane.bytesReceived >= reversedLane.bytesReceived -> forwardLane
                else -> reversedLane
            }
        }
    }

    private fun lanePriority(status: ReceiverStatus): Int = when (status) {
        ReceiverStatus.CAPTURED -> 5
        ReceiverStatus.RECEIVING -> 4
        ReceiverStatus.SIGNAL_DETECTED -> 3
        ReceiverStatus.ERROR -> 2
        ReceiverStatus.ARMED -> 1
        ReceiverStatus.DISARMED -> 0
    }

    private fun buildDebugTelemetry(
        frame: LuminanceFrame,
        dtMs: Float,
        trackingStatus: TrackingStatus,
        locked: BlobDetectionResult.Locked?,
        forwardSnapshot: FrameBlobSnapshot,
    ): OpticalDebugTelemetry {
        val adaptive = if (blobSampler is RoiBlobSampler) {
            blobSampler.adaptiveTelemetry()
        } else {
            AdaptiveBrightnessTelemetry(enabled = false)
        }
        return OpticalDebugTelemetry(
            frameDtMs = dtMs,
            rotationDegrees = frame.normalizedRotation,
            viewportResolution = if (frame.viewportWidth > 0) "${frame.viewportWidth}x${frame.viewportHeight}" else "unset",
            uprightFrameResolution = "${frame.uprightWidth}x${frame.uprightHeight}",
            discoveryStage = discoveryDecoder.stage,
            activeProfile = discoveryDecoder.activeDescriptor?.profile
                ?: (if (wasTrackerLocked) lockedStripProfile else null)
                ?: if (discoveryDecoder.stage == DiscoveryStage.SEEK_DISCOVERY && lastCaptureIdleActive) {
                    lastCapturedProfile
                } else {
                    null
                },
            aggregateBrightness = lastAggregateBrightness,
            discoveryLowLevel = discoveryDecoder.lowLevel,
            discoveryHighLevel = discoveryDecoder.highLevel,
            monochromeBytesReceived = monoBytesReceived,
            monochromeExpectedBytes = monoExpectedBytes,
            monochromeRecentHexBytes = monoRecentBytes.toList(),
            trackingStatus = trackingStatus,
            stripAngleDeg = locked?.cutoutQuad?.angleDegrees ?: 0f,
            stripPitchPx = locked?.pitchUprightPx ?: 0f,
            perspectiveC = locked?.perspectiveC ?: 0f,
            litSlotCount = locked?.litSlotCount ?: 0,
            adaptive = adaptive,
            liveLaneMask = forwardSnapshot.laneMask,
            parallelGroupBitCount = parallelLaneDecoder.currentGroupBitCount,
            parallelGroupsDecoded = parallelLaneDecoder.groupsDecoded,
            forwardLane = forwardLane.toSnapshot(),
            reversedLane = reversedLane.toSnapshot(),
        )
    }

    private fun buildLightDebugTelemetry(): OpticalDebugTelemetry {
        val adaptive = if (blobSampler is RoiBlobSampler) {
            blobSampler.adaptiveTelemetry()
        } else {
            AdaptiveBrightnessTelemetry(enabled = false)
        }
        return OpticalDebugTelemetry(
            aggregateBrightness = lastAggregateBrightness,
            discoveryLowLevel = discoveryDecoder.lowLevel,
            discoveryHighLevel = discoveryDecoder.highLevel,
            adaptive = adaptive,
        )
    }

    private fun logLifecycle(message: String) {
        onDebugLog?.invoke(message)
    }

    private fun logDebug(message: String) {
        if (debugLoggingEnabled) {
            onDebugLog?.invoke(message)
        }
    }

    companion object {
        private const val MAX_RECENT_HEX_BYTES = 40
        private const val RGB_RING_CAPACITY = 160
        private const val CUTOUT_STRIP_COLS = 40
        private const val CUTOUT_STRIP_ROWS = 7
        private const val CUTOUT_COMPACT_GRID = 15
        private const val CUTOUT_COMPACT_TOP_SAMPLES = 45
        private const val SEEK_EXPOSURE_GRID = 8
        private const val SEEK_EXPOSURE_SAMPLE_COUNT = SEEK_EXPOSURE_GRID * SEEK_EXPOSURE_GRID
        private const val SEEK_EXPOSURE_SAMPLE_STRIDE_FRAMES = 8
        private const val CROSSTALK_VALLEY_DEADBAND = 0.30f
        private const val CROSSTALK_VALLEY_SPAN = 0.55f
        private const val MAX_CROSSTALK_ALPHA = 0.20f

        /**
         * Maps an ALL-HIGH inter-slot valley-to-peak contrast ratio to a bounded 1D neighbor
         * crosstalk subtraction factor `alpha in [0f, 0.20f]`. Returns `0f` for bare separated
         * LEDs (`valleyRatio <= 0.30f`) so bare-strip sampling is completely untouched.
         */
        internal fun estimateDiffuserCrosstalkAlpha(valleyToPeakRatio: Float): Float {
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
        internal fun deconvolveAdjacentLanes(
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
