package com.dogecoding.android_embedded.inertia.components.optical_output.protocol

import com.dogecoding.android_embedded.inertia.components.optical_output.vision.AdaptiveBrightnessTelemetry
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.BitOrderMode
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.BlobLayoutPreset
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.BlobRegion
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.DetectedBitDirection
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.FrameBlobSnapshot
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.StripCutoutQuad
import com.dogecoding.android_embedded.inertia.components.optical_output.vision.TrackingStatus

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
