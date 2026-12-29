package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

import com.dogecoding.android_embedded.inertia.components.smoke_signals.ReceiverStatus
import com.dogecoding.android_embedded.inertia.components.smoke_signals.ScannerEventKind
import com.dogecoding.android_embedded.inertia.components.smoke_signals.ScannerNotificationEvent
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.AdaptiveBrightnessTelemetry
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BitOrderMode
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobDetectionResult
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobDetector
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobRegion
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobSampler
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.DetectedBitDirection
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.FrameBlobSnapshot
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.LaneCountMode
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.LuminanceFrame
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.RoiBlobSampler
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripCutoutQuad
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StubBlobDetector
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.ThresholdConfig
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.TrackingStatus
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

/**
 * Coordinates the per-frame optical demodulation pipeline on the camera analysis thread, gated
 * behind mandatory **Discovery v1** (`25,000 µs/cell`, 40 Hz, Direct NRZ + DC-balanced 4B/5B):
 *
 * 1. `LuminanceFrame -> OpticalStripTracker (1D N-blob strip tracking) -> RoiBlobSampler (N-lane ROIs)`
 * 2. **Mandatory Discovery v1 ([FourBFiveBDecoder])** on aggregate brightness across
 *    participating blobs: `1 0 1 0 1 1 0` (7 cells = 175 ms) → 5-cell balanced 4B/5B Profile nibble
 *    (`0x00..0x06` mono `1..64` regions, `0x08..0x0E` RGB `1..64` regions) → 50 ms LOW handover.
 *    RGB discovery HIGH cells cycle `W(7), Y(6), C(3), M(5), G(2), R(4), B(1)` for per-region
 *    8-color calibration via [RgbPrototypeDemapper].
 * 3. **Payload Dispatch** (50 ms after final profile cell ends):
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
    private val cutoutSampler = CutoutFrameSampler()
    private val laneLevelTracker = DiscoveryLaneLevelTracker()
    private val rgbCalibrator = RgbDiscoveryCalibrator()
    private val lockTracker = StripLockStateTracker()
    private val payloadCoordinator = PayloadDecodeCoordinator(
        packetFramer = packetFramer,
        parallelLaneDecoder = parallelLaneDecoder,
        clockNowEpochMs = clockNowEpochMs,
        isDebugLoggingEnabled = { debugLoggingEnabled },
        onDebugLog = { logDebug(it) },
    )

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

    @Volatile
    private var armed: Boolean = true

    private var captureSequence: Long = 0L
    private var streamSessionId: Long = 0L
    private var activeStreamStartedAtNs: Long = 0L
    private var lastCaptureIdleActive: Boolean = false
    private var lastCapturedProfile: OpticalProfile? = null
    private var lastCapturedDirection: DetectedBitDirection? = null

    @Volatile
    private var manualRegions: List<BlobRegion> = _state.value.regions

    @Volatile
    private var autoTrackingEnabled: Boolean = blobDetector !is StubBlobDetector

    @Volatile
    private var laneCountMode: LaneCountMode = LaneCountMode.AUTO

    @Volatile
    private var bitOrderMode: BitOrderMode = BitOrderMode.AUTO

    @Volatile
    var debugLoggingEnabled: Boolean = false

    private var lastFrameTimestampNs: Long = 0L
    private var lastExposureLockRequest: Boolean = false
    private var activeCrosstalkAlpha: Float = 0f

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
        lockTracker.resetLockState()
        laneLevelTracker.resetPrevFrame()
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
                discoveryStepProgress = 0f,
                symbolsReceivedInBurst = 0,
                symbolCellProgress = 0,
                streamElapsedMs = 0L,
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
                    forwardLane = payloadCoordinator.forwardLaneSnapshot(),
                    reversedLane = payloadCoordinator.reversedLaneSnapshot(),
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
        lockTracker.resetLockState()
        laneLevelTracker.resetPrevFrame()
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
                discoveryStepProgress = 0f,
                symbolsReceivedInBurst = 0,
                symbolCellProgress = 0,
                streamElapsedMs = 0L,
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
                    forwardLane = payloadCoordinator.forwardLaneSnapshot(),
                    reversedLane = payloadCoordinator.reversedLaneSnapshot(),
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
        lockTracker.resetLockState()
        laneLevelTracker.resetPrevFrame()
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
        lockTracker.resetLockState()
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

    fun setLaneCountMode(mode: LaneCountMode) {
        if (laneCountMode == mode) return
        laneCountMode = mode
        blobDetector.setManualLaneCount(mode.laneCount)
        clearAllPartialDecodeState(clearRecent = false, clearLockedProfile = true)
        pipelineLastError = null
        pipelineStatusStickyError = false
        blobDetector.reset()
        blobSampler.reset()
        lockTracker.resetLockState()
        laneLevelTracker.resetPrevFrame()
        val trackStatus = if (autoTrackingEnabled) TrackingStatus.SEARCHING else TrackingStatus.MANUAL
        _state.update {
            it.copy(
                discoveryStage = DiscoveryStage.SEEK_DISCOVERY,
                activeProfile = null,
                laneCountMode = mode,
                regions = manualRegions,
                cutoutQuad = null,
                trackingStatus = trackStatus,
                debug = it.debug.copy(
                    discoveryStage = DiscoveryStage.SEEK_DISCOVERY,
                    activeProfile = null,
                    laneCountMode = mode,
                    trackingStatus = trackStatus,
                ),
            )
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
        payloadCoordinator.clearLastErrors()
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
        val prevFrameTimestampNs = lastFrameTimestampNs
        val dtMs = if (prevFrameTimestampNs > 0L && frame.timestampNs > prevFrameTimestampNs) {
            (frame.timestampNs - prevFrameTimestampNs) / 1_000_000f
        } else {
            0f
        }
        lastFrameTimestampNs = frame.timestampNs

        if (!armed) {
            handleDisarmedFrame(frame, dtMs)
            return
        }

        // 1. Keep full-frame discovery modulation listening active whenever we are seeking or
        //    reading Discovery v1, and turn it off during locked payload decode (< 0.5 ms/frame).
        val stageBeforeDetect = discoveryDecoder.stage
        val shouldListenGlobalDiscovery = autoTrackingEnabled &&
            (stageBeforeDetect != DiscoveryStage.PAYLOAD_PARALLEL) &&
            (stageBeforeDetect != DiscoveryStage.PAYLOAD_MONOCHROME || lockTracker.discoveryUsingGlobalSource)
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

        lockTracker.reconcileLockTransition(
            locked = locked,
            discoveryDecoder = discoveryDecoder,
            blobSampler = blobSampler,
            onResetDiscoveryLaneCalibration = { resetDiscoveryLaneCalibration() },
            onParallelTrackingLost = { lostDetail ->
                clearAllPartialDecodeState(
                    clearRecent = false,
                    clearLockedProfile = true,
                    clearExpectedLaneHint = false,
                )
                pipelineLastError = lostDetail
                pipelineStatusStickyError = true
                emitEvent(ScannerEventKind.TRACKING_LOST, "Tracking Lost", lostDetail)
            },
            onSeekTrackingLost = { lostDetail ->
                emitEvent(ScannerEventKind.TRACKING_LOST, "Tracking Lost", lostDetail)
            },
            onLifecycleLog = { logLifecycle(it) },
        )

        if (blobSampler is RoiBlobSampler) {
            blobSampler.stripAxisUpright = locked?.let { it.axisDirX to it.axisDirY }
            blobSampler.slotOffBaselines = locked?.slotOffBaselines
        }

        // 2. Sample participating blobs & select Discovery v1 brightness source.
        var forwardSnapshot = blobSampler.sample(frame, samplingRegions)
        var usedSingleCutoutRgb = false
        var lockedAggregateBrightness = if (locked != null && locked.regions.size == 1) {
            if (frame.hasColorPlanes &&
                cutoutSampler.sampleSingleLaneCutoutRgb(frame, locked.cutoutQuad, cutoutSampler.singleCutoutRgbOut)
            ) {
                usedSingleCutoutRgb = true
                cutoutSampler.singleCutoutRgbOut[3]
            } else {
                cutoutSampler.sampleSingleLaneCutoutBrightness(frame, locked.cutoutQuad)
                    ?: cutoutSampler.computeAggregateBrightness(forwardSnapshot)
            }
        } else {
            cutoutSampler.computeAggregateBrightness(forwardSnapshot)
        }
        lockTracker.updateLockedAggregateMonitor(locked, lockedAggregateBrightness)

        val discoveryBrightness = lockTracker.selectDiscoveryBrightness(
            locked = locked,
            lockedAggregateBrightness = lockedAggregateBrightness,
            lastAggregateBrightness = lastAggregateBrightness,
            autoTrackingEnabled = autoTrackingEnabled,
            blobDetector = blobDetector,
            discoveryDecoder = discoveryDecoder,
            lastFrameTimestampNs = prevFrameTimestampNs,
        )
        lastAggregateBrightness = discoveryBrightness

        var channelCount = forwardSnapshot.channels.size
        if (channelCount > 0) {
            captureChannelSamples(forwardSnapshot, usedSingleCutoutRgb)
        }

        // 3. Step mandatory Discovery v1 + shared 1-lane (0x00) Direct-NRZ 4B/5B decoder.
        var justStartedParallelPayload = false
        if (discoveryDecoder.stage != DiscoveryStage.PAYLOAD_PARALLEL) {
            if (channelCount > 0 && (locked != null || !autoTrackingEnabled) &&
                discoveryDecoder.stage != DiscoveryStage.PAYLOAD_MONOCHROME
            ) {
                var ringHasCutout = usedSingleCutoutRgb
                if (!ringHasCutout && locked != null && frame.hasColorPlanes) {
                    ringHasCutout = cutoutSampler.sampleSingleLaneCutoutRgb(
                        frame,
                        locked.cutoutQuad,
                        cutoutSampler.singleCutoutRgbOut,
                    )
                }
                rgbCalibrator.pushDiscoveryRingSample(
                    timestampNs = frame.timestampNs,
                    slotCount = channelCount,
                    hasCutoutRgb = ringHasCutout,
                    cutoutR = if (ringHasCutout) cutoutSampler.singleCutoutRgbOut[0] else 0f,
                    cutoutG = if (ringHasCutout) cutoutSampler.singleCutoutRgbOut[1] else 0f,
                    cutoutB = if (ringHasCutout) cutoutSampler.singleCutoutRgbOut[2] else 0f,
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
                            lockTracker.discoveryUsingGlobalSource,
                        ),
                    )
                }

                is FourBFiveBDecodeEvent.DelimiterLocked -> {
                    logLifecycle("DISCOVERY v${decodeEvent.version} KICK LOCKED (low=${"%.2f".format(Locale.US, discoveryDecoder.lowLevel)} high=${"%.2f".format(Locale.US, discoveryDecoder.highLevel)} global=${lockTracker.discoveryUsingGlobalSource})")
                }

                is FourBFiveBDecodeEvent.DescriptorValidated -> {
                    val desc = decodeEvent.descriptor
                    streamSessionId++
                    activeStreamStartedAtNs = frame.timestampNs
                    rgbCalibrator.recordDiscoveryTiming(
                        discoveryStartNs = decodeEvent.discoveryStartNs,
                        descriptorEndNs = decodeEvent.descriptorEndNs,
                        payloadStartNs = decodeEvent.payloadStartNs,
                        prefixCells = decodeEvent.prefixCells,
                    )
                    lockTracker.onDescriptorValidatedBegin(desc.profile)
                    val prevLocked = locked
                    val reLocked = if (autoTrackingEnabled) {
                        blobDetector.onDiscoveryValidated(desc.laneCount, frame) as? BlobDetectionResult.Locked
                    } else {
                        blobDetector.setExpectedLaneCount(desc.laneCount)
                        null
                    }
                    if (reLocked != null) {
                        val regionsChanged = lockTracker.applyDescriptorRelock(prevLocked, reLocked)
                        locked = reLocked
                        samplingRegions = reLocked.regions
                        trackingStatus = TrackingStatus.LOCKED
                        if (regionsChanged) {
                            if (!lockTracker.discoveryUsingGlobalSource) {
                                discoveryDecoder.notifyHandoverBrightnessScaleChanged()
                            }
                            blobSampler.reset()
                            val canPreserveRgbRing = desc.profile.isRgb &&
                                prevLocked != null &&
                                prevLocked.regions.size >= desc.laneCount &&
                                rgbCalibrator.hasRingSamples
                            if (canPreserveRgbRing) {
                                laneLevelTracker.resetCalibration()
                                rgbCalibrator.resetPreservingRing()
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
                            lockedAggregateBrightness = if (reLocked.regions.size == 1) {
                                if (frame.hasColorPlanes &&
                                    cutoutSampler.sampleSingleLaneCutoutRgb(
                                        frame,
                                        reLocked.cutoutQuad,
                                        cutoutSampler.singleCutoutRgbOut,
                                    )
                                ) {
                                    usedSingleCutoutRgb = true
                                    cutoutSampler.singleCutoutRgbOut[3]
                                } else {
                                    cutoutSampler.sampleSingleLaneCutoutBrightness(frame, reLocked.cutoutQuad)
                                        ?: cutoutSampler.computeAggregateBrightness(forwardSnapshot)
                                }
                            } else {
                                cutoutSampler.computeAggregateBrightness(forwardSnapshot)
                            }
                            if (channelCount > 0) {
                                captureChannelSamples(forwardSnapshot, usedSingleCutoutRgb)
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
                    justStartedParallelPayload = handlePayloadStarted(
                        decodeEvent = decodeEvent,
                        frame = frame,
                        locked = locked,
                        lockedAggregateBrightness = lockedAggregateBrightness,
                        forwardSnapshot = forwardSnapshot,
                        channelCount = channelCount,
                        usedSingleCutoutRgb = usedSingleCutoutRgb,
                    )
                }

                is FourBFiveBDecodeEvent.PayloadSymbol -> {
                    val captured = payloadCoordinator.onMonochromeSymbol(
                        symbol = decodeEvent.symbol,
                        discoveryBrightness = discoveryBrightness,
                        onAbort = { reason, kind, title -> abortToFullDiscovery(reason, kind, title) },
                    )
                    if (captured != null) {
                        val displayRegions = CutoutFrameSampler.tagRegionsWithLogicalLanes(samplingRegions, 1)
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

                is FourBFiveBDecodeEvent.Failed -> handleDiscoveryFailed(decodeEvent)
            }

            // Observe per-slot discovery levels, 8-state RGB descriptor cells, and 50 ms handover
            // LOW interior AFTER `discoveryDecoder.process()` has advanced `cellStartNs` and `stage`.
            observePostDiscoveryFrame(
                timestampNs = frame.timestampNs,
                discoveryBrightness = discoveryBrightness,
                lockedAggregateBrightness = lockedAggregateBrightness,
                locked = locked,
                channelCount = channelCount,
                forwardSnapshot = forwardSnapshot,
            )
        }

        // 4. Step ParallelLaneDecoder whenever multi-lane / RGB parallel payload is active
        //    (including on the exact PayloadStarted frame so Cell 0 is never missed).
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
                val payloadStreamVals = if (activeProfile.isRgb) {
                    rgbCalibrator.buildCurrentPayloadStreams(
                        slotCount = channelCount,
                        regionCount = expectedRegions,
                        crosstalkAlpha = activeCrosstalkAlpha,
                    )
                } else {
                    laneLevelTracker.prepareCurrentLogicalLanes(
                        channelCount = channelCount,
                        expectedLanes = expectedRegions,
                        crosstalkAlpha = activeCrosstalkAlpha,
                        sampler = cutoutSampler,
                    )
                }
                val parallelCapture = payloadCoordinator.stepParallelPayload(
                    frameTimestampNs = frame.timestampNs,
                    laneValues = payloadStreamVals,
                    profile = activeProfile,
                    bitOrderMode = bitOrderMode,
                    onAbort = { reason, kind, title, diagTrace ->
                        abortToFullDiscovery(reason, kind, title, diagTrace)
                    },
                )
                if (parallelCapture != null) {
                    val (direction, packet) = parallelCapture
                    val displayRegions = CutoutFrameSampler.tagRegionsWithLogicalLanes(samplingRegions, expectedRegions)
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
            laneLevelTracker.commitPrevFrame(channelCount, frame.timestampNs)
            rgbCalibrator.commitPrevFrame(channelCount)
        }

        // 5. Publish live pipeline state & AE lock request.
        publishLiveFrameState(
            frame = frame,
            dtMs = dtMs,
            trackingStatus = trackingStatus,
            locked = locked,
            samplingRegions = samplingRegions,
            forwardSnapshot = forwardSnapshot,
        )
    }

    internal fun sampleSingleLaneCutoutBrightness(
        frame: LuminanceFrame,
        quad: StripCutoutQuad,
    ): Float? = cutoutSampler.sampleSingleLaneCutoutBrightness(frame, quad)

    internal fun sampleSingleLaneCutoutRgb(
        frame: LuminanceFrame,
        quad: StripCutoutQuad,
        outRgba: FloatArray,
    ): Boolean = cutoutSampler.sampleSingleLaneCutoutRgb(frame, quad, outRgba)

    private fun handleDisarmedFrame(frame: LuminanceFrame, dtMs: Float) {
        requestExposureLock(false)
        val forwardSnapshot = blobSampler.sample(frame, manualRegions)
        lastAggregateBrightness = cutoutSampler.computeAggregateBrightness(forwardSnapshot)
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
    }

    private fun captureChannelSamples(
        forwardSnapshot: FrameBlobSnapshot,
        usedSingleCutoutRgb: Boolean,
    ) {
        laneLevelTracker.captureFromSnapshot(forwardSnapshot)
        rgbCalibrator.captureFromSnapshot(
            snapshot = forwardSnapshot,
            singleCutoutRgbOverride = if (usedSingleCutoutRgb) cutoutSampler.singleCutoutRgbOut else null,
        )
    }

    private fun handlePayloadStarted(
        decodeEvent: FourBFiveBDecodeEvent.PayloadStarted,
        frame: LuminanceFrame,
        locked: BlobDetectionResult.Locked?,
        lockedAggregateBrightness: Float,
        forwardSnapshot: FrameBlobSnapshot,
        channelCount: Int,
        usedSingleCutoutRgb: Boolean,
    ): Boolean {
        val desc = decodeEvent.descriptor
        pipelineLastError = null
        pipelineStatusStickyError = false
        if (desc.profile.isMonochrome) {
            payloadCoordinator.resetMonochromeState(clearRecent = false)
            payloadCoordinator.setMonochromeSignalDetected()
            if ((lockTracker.discoveryUsingGlobalSource || lockTracker.recalibrateLockedAtPayloadStart) && locked != null) {
                val lockedLow = lockTracker.handoverLockedLowMeanOr(lockedAggregateBrightness)
                val discContrast = (discoveryDecoder.highLevel - discoveryDecoder.lowLevel).coerceIn(0.10f, 0.20f)
                val seededHigh = maxOf(
                    lockedLow + discContrast,
                    if (lockedAggregateBrightness >= lockedLow + 0.12f) lockedAggregateBrightness else 0f,
                ).coerceAtMost(1f)
                lockTracker.discoveryUsingGlobalSource = false
                lockTracker.recalibrateLockedAtPayloadStart = false
                discoveryDecoder.recalibrateLevels(
                    newLow = lockedLow,
                    newHigh = seededHigh,
                    currentBrightness = lockedAggregateBrightness,
                    timestampNs = frame.timestampNs,
                )
            }
            logLifecycle("PAYLOAD START [v1 1-Lane Direct-NRZ 4B/5B, locked=${locked != null}]")
            return false
        }

        val wasRecalibrating = lockTracker.recalibrateLockedAtPayloadStart
        lockTracker.discoveryUsingGlobalSource = false
        lockTracker.recalibrateLockedAtPayloadStart = false

        if (desc.profile.isRgb) {
            payloadCoordinator.resetParallelLanes(
                channelsPerRegion = DiscoveryProtocol.RGB_CHANNELS_PER_REGION,
                clearRecent = false,
            )
            if (channelCount < desc.laneCount) {
                abortToFullDiscovery(
                    reason = "${desc.profile.label} requires ${desc.laneCount} resolved optical regions, got $channelCount",
                    kind = ScannerEventKind.FRAME_FAILED,
                    title = "${desc.profile.label} Failed",
                )
                return false
            }
            val activeXtalk = CutoutFrameSampler.estimateDiffuserCrosstalkAlpha(locked?.interSlotValleyRatio ?: 0f)
            activeCrosstalkAlpha = activeXtalk
            val calibratedPrototypes = rgbCalibrator.startParallelPayload(
                descriptor = desc,
                payloadStartNs = decodeEvent.payloadStartNs,
                slotCount = channelCount,
                crosstalkAlpha = activeXtalk,
                wasRecalibrating = wasRecalibrating,
                preferSingleCutout = usedSingleCutoutRgb,
                discoveryLowLevel = discoveryDecoder.lowLevel,
                discoveryHighLevel = discoveryDecoder.highLevel,
                laneLevelTracker = laneLevelTracker,
                parallelLaneDecoder = parallelLaneDecoder,
            )
            logLifecycle(
                String.format(
                    Locale.US,
                    "PAYLOAD START [v1 %s Direct-NRZ 4B/5B] regions=%d streams=%d slots=%d proto=%b xtalk=%.2f",
                    desc.profile.label,
                    desc.laneCount,
                    desc.streamCount,
                    channelCount,
                    calibratedPrototypes,
                    activeXtalk,
                ),
            )
            return true
        }

        rgbCalibrator.activeRgbUsingPrototypes = false
        val expectedLanes = desc.laneCount
        payloadCoordinator.resetParallelLanes(channelsPerRegion = 1, clearRecent = false)
        if (channelCount < expectedLanes) {
            abortToFullDiscovery(
                reason = "${desc.profile.label} requires $expectedLanes resolved optical regions, got $channelCount",
                kind = ScannerEventKind.FRAME_FAILED,
                title = "${desc.profile.label} Failed",
            )
            return false
        }
        val activeXtalk = CutoutFrameSampler.estimateDiffuserCrosstalkAlpha(locked?.interSlotValleyRatio ?: 0f)
        activeCrosstalkAlpha = activeXtalk
        val initLevels = laneLevelTracker.startParallelPayload(
            expectedLanes = expectedLanes,
            slotCount = channelCount,
            payloadStartNs = decodeEvent.payloadStartNs,
            discoveryLowLevel = discoveryDecoder.lowLevel,
            discoveryHighLevel = discoveryDecoder.highLevel,
            crosstalkAlpha = activeXtalk,
            sampler = cutoutSampler,
            parallelLaneDecoder = parallelLaneDecoder,
        )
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
        return true
    }

    private fun handleDiscoveryFailed(decodeEvent: FourBFiveBDecodeEvent.Failed) {
        activeStreamStartedAtNs = 0L
        parallelLaneDecoder.reset()
        lockTracker.onDiscoveryFailed()
        resetDiscoveryLaneCalibration()
        payloadCoordinator.resetAll(clearRecent = false)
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

    private fun observePostDiscoveryFrame(
        timestampNs: Long,
        discoveryBrightness: Float,
        lockedAggregateBrightness: Float,
        locked: BlobDetectionResult.Locked?,
        channelCount: Int,
        forwardSnapshot: FrameBlobSnapshot,
    ) {
        val postStage = discoveryDecoder.stage
        if (postStage != DiscoveryStage.TRAINING &&
            postStage != DiscoveryStage.READING_DESCRIPTOR &&
            postStage != DiscoveryStage.PAYLOAD_GUARD
        ) {
            return
        }
        if (channelCount <= 0) return
        if (locked != null || !autoTrackingEnabled) {
            val recordedHandover = laneLevelTracker.observeDiscoveryLevels(
                stage = postStage,
                timestampNs = timestampNs,
                aggregateBrightness = discoveryBrightness,
                snapshot = forwardSnapshot,
                discoveryDecoder = discoveryDecoder,
                blobSampler = blobSampler,
                recalibrateLockedAtPayloadStart = lockTracker.recalibrateLockedAtPayloadStart,
            )
            if (recordedHandover) {
                rgbCalibrator.recordHandoverLow(channelCount)
            }
            if (locked != null && discoveryDecoder.isInHandoverInterior(timestampNs)) {
                lockTracker.recordHandoverLockedLow(lockedAggregateBrightness)
            }
        }
    }

    private fun publishLiveFrameState(
        frame: LuminanceFrame,
        dtMs: Float,
        trackingStatus: TrackingStatus,
        locked: BlobDetectionResult.Locked?,
        samplingRegions: List<BlobRegion>,
        forwardSnapshot: FrameBlobSnapshot,
    ) {
        val currentStage = discoveryDecoder.stage
        val currentProfile = lockTracker.resolveDisplayProfile(
            discoveryDecoder = discoveryDecoder,
            lastCaptureIdleActive = lastCaptureIdleActive,
            lastCapturedProfile = lastCapturedProfile,
        )
        val shouldLockAe = locked != null ||
            currentStage == DiscoveryStage.PAYLOAD_GUARD ||
            currentStage == DiscoveryStage.PAYLOAD_MONOCHROME ||
            currentStage == DiscoveryStage.PAYLOAD_PARALLEL
        requestExposureLock(shouldLockAe)
        cutoutSampler.emitSeekExposureHintIfNeeded(
            frame = frame,
            allowAdjust = !shouldLockAe &&
                currentStage == DiscoveryStage.SEEK_DISCOVERY &&
                blobDetector.globalDiscoveryBrightness == null,
            onSeekExposureHint = onSeekExposureHint,
        )

        val (status, activeDir, bytesRx, expectedBytes, errText) = payloadCoordinator.computeHudStatus(
            stage = currentStage,
            bitOrderMode = bitOrderMode,
            activeProfile = discoveryDecoder.activeDescriptor?.profile,
            pipelineStatusStickyError = pipelineStatusStickyError,
            pipelineLastError = pipelineLastError,
            lastCaptureIdleActive = lastCaptureIdleActive,
            lastCapturedDirection = lastCapturedDirection,
        )
        val totalTicks = payloadCoordinator.totalTicks()
        val stepProgress = when (currentStage) {
            DiscoveryStage.PAYLOAD_PARALLEL ->
                (parallelLaneDecoder.currentGroupBitCount.toFloat() / DiscoveryProtocol.CELLS_PER_GROUP.toFloat())
                    .coerceIn(0f, 1f)
            else -> discoveryDecoder.stageProgress(frame.timestampNs)
        }
        val symbolsRx = payloadCoordinator.symbolsReceivedInBurst(
            stage = currentStage,
            bitOrderMode = bitOrderMode,
            activeProfile = discoveryDecoder.activeDescriptor?.profile,
        )
        val cellProgress = when (currentStage) {
            DiscoveryStage.READING_DESCRIPTOR,
            DiscoveryStage.PAYLOAD_MONOCHROME,
            -> discoveryDecoder.currentGroupBitCount
            DiscoveryStage.PAYLOAD_PARALLEL -> parallelLaneDecoder.currentGroupBitCount
            else -> 0
        }
        val elapsedMs = if (activeStreamStartedAtNs > 0L && frame.timestampNs >= activeStreamStartedAtNs) {
            (frame.timestampNs - activeStreamStartedAtNs) / 1_000_000L
        } else {
            0L
        }
        val displayRegions = CutoutFrameSampler.tagRegionsWithLogicalLanes(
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
                streamSessionId = streamSessionId,
                discoveryStepProgress = stepProgress,
                symbolsReceivedInBurst = symbolsRx,
                symbolCellProgress = cellProgress,
                streamElapsedMs = elapsedMs,
                lastError = errText,
                debug = debugTelemetry,
            )
        }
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
        val totalTicks = payloadCoordinator.totalTicks()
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

        clearAllPartialDecodeState(clearRecent = false, clearLockedProfile = !lockTracker.wasTrackerLocked)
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
                streamSessionId = streamSessionId,
                discoveryStepProgress = 0f,
                symbolsReceivedInBurst = 0,
                symbolCellProgress = 0,
                streamElapsedMs = 0L,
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

    private fun abortToFullDiscovery(
        reason: String,
        kind: ScannerEventKind,
        title: String,
        diagTrace: String? = null,
    ) {
        clearAllPartialDecodeState(
            clearRecent = false,
            clearLockedProfile = !lockTracker.wasTrackerLocked,
            clearExpectedLaneHint = false,
        )
        lastCaptureIdleActive = false
        pipelineLastError = reason
        pipelineStatusStickyError = true
        emitEvent(kind = kind, title = title, detail = reason)
        val diagSuffix = if (!diagTrace.isNullOrBlank()) " | $diagTrace" else ""
        logLifecycle("ABORT -> FULL DISCOVERY ($title): $reason$diagSuffix")
    }

    private fun clearAllPartialDecodeState(
        clearRecent: Boolean = false,
        clearLockedProfile: Boolean = true,
        clearExpectedLaneHint: Boolean = clearLockedProfile,
    ) {
        activeStreamStartedAtNs = 0L
        discoveryDecoder.reset()
        parallelLaneDecoder.reset()
        lockTracker.resetDiscoverySourceState(clearLockedProfile = clearLockedProfile)
        if (clearExpectedLaneHint) {
            blobDetector.setExpectedLaneCount(null)
        }
        resetDiscoveryLaneCalibration()
        payloadCoordinator.resetAll(clearRecent = clearRecent)
    }

    private fun resetDiscoveryLaneCalibration() {
        laneLevelTracker.resetCalibration()
        rgbCalibrator.reset()
    }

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

    private fun requestExposureLock(locked: Boolean) {
        if (lastExposureLockRequest != locked) {
            lastExposureLockRequest = locked
            onExposureLockRequested?.invoke(locked)
        }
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
            activeProfile = lockTracker.resolveDisplayProfile(
                discoveryDecoder = discoveryDecoder,
                lastCaptureIdleActive = lastCaptureIdleActive,
                lastCapturedProfile = lastCapturedProfile,
            ),
            aggregateBrightness = lastAggregateBrightness,
            discoveryLowLevel = discoveryDecoder.lowLevel,
            discoveryHighLevel = discoveryDecoder.highLevel,
            monochromeBytesReceived = payloadCoordinator.monochromeBytesReceived,
            monochromeExpectedBytes = payloadCoordinator.monochromeExpectedBytes,
            monochromeRecentHexBytes = payloadCoordinator.monochromeRecentHexBytes(),
            trackingStatus = trackingStatus,
            laneCountMode = laneCountMode,
            stripAngleDeg = locked?.cutoutQuad?.angleDegrees ?: 0f,
            stripPitchPx = locked?.pitchUprightPx ?: 0f,
            perspectiveC = locked?.perspectiveC ?: 0f,
            litSlotCount = locked?.litSlotCount ?: 0,
            adaptive = adaptive,
            liveLaneMask = forwardSnapshot.laneMask,
            parallelGroupBitCount = parallelLaneDecoder.currentGroupBitCount,
            parallelGroupsDecoded = parallelLaneDecoder.groupsDecoded,
            forwardLane = payloadCoordinator.forwardLaneSnapshot(),
            reversedLane = payloadCoordinator.reversedLaneSnapshot(),
        )
    }

    private fun buildLightDebugTelemetry(): OpticalDebugTelemetry {
        val adaptive = if (blobSampler is RoiBlobSampler) {
            blobSampler.adaptiveTelemetry()
        } else {
            AdaptiveBrightnessTelemetry(enabled = false)
        }
        return OpticalDebugTelemetry(
            laneCountMode = laneCountMode,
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
        internal fun estimateDiffuserCrosstalkAlpha(valleyToPeakRatio: Float): Float =
            CutoutFrameSampler.estimateDiffuserCrosstalkAlpha(valleyToPeakRatio)

        internal fun deconvolveAdjacentLanes(
            src: FloatArray,
            dst: FloatArray,
            laneCount: Int,
            alpha: Float,
        ) = CutoutFrameSampler.deconvolveAdjacentLanes(src, dst, laneCount, alpha)
    }
}
