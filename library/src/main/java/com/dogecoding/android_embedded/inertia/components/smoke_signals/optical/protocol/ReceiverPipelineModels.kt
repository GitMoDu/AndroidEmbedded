package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

import com.dogecoding.android_embedded.inertia.components.smoke_signals.ReceiverStatus
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.AdaptiveBrightnessTelemetry
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BitOrderMode
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobLayoutPreset
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobRegion
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.DetectedBitDirection
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.FrameBlobSnapshot
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.LaneCountMode
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripCutoutQuad
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.TrackingStatus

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
    val laneCountMode: LaneCountMode = LaneCountMode.AUTO,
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
    val laneCountMode: LaneCountMode = LaneCountMode.AUTO,
    val bitOrderMode: BitOrderMode = BitOrderMode.AUTO,
    val activeDirection: DetectedBitDirection? = null,
    val latestSnapshot: FrameBlobSnapshot? = null,
    val clockTicksObserved: Long = 0L,
    val bytesReceivedInBurst: Int = 0,
    val expectedBytesInBurst: Int? = null,
    val streamSessionId: Long = 0L,
    val discoveryStepProgress: Float = 0f,
    val symbolsReceivedInBurst: Int = 0,
    val symbolCellProgress: Int = 0,
    val streamElapsedMs: Long = 0L,
    val captureSequence: Long = 0L,
    val lastCapturedPacket: CapturedOpticalPacket? = null,
    val captureHistory: List<CapturedOpticalPacket> = emptyList(),
    val lastError: String? = null,
    val debug: OpticalDebugTelemetry = OpticalDebugTelemetry(),
) {
    /**
     * True once Discovery v1 has validated a profile (`PAYLOAD_GUARD`) and throughout active
     * monochrome or parallel payload reception.
     */
    val isValidStreamActive: Boolean
        get() = discoveryStage == DiscoveryStage.PAYLOAD_GUARD ||
            discoveryStage == DiscoveryStage.PAYLOAD_MONOCHROME ||
            discoveryStage == DiscoveryStage.PAYLOAD_PARALLEL
}

internal class InitialParallelLaneLevels(
    val low: FloatArray,
    val high: FloatArray,
    val awaitingHighCalibration: BooleanArray,
)

internal sealed interface PacketParseOutcome {
    data class Captured(val packet: CapturedOpticalPacket) : PacketParseOutcome
    data class Rejected(val reason: String, val isCrcError: Boolean) : PacketParseOutcome
}

internal data class HudStatusTuple(
    val status: ReceiverStatus,
    val activeDirection: DetectedBitDirection?,
    val bytesReceived: Int,
    val expectedBytes: Int?,
    val lastError: String?,
)
