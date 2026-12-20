package com.dogecoding.android_embedded.inertia.components.smoke_signals

/**
 * Physical signalling medium for an `Inertia::Components::SmokeSignals` transport.
 *
 * Optical and future acoustic transports share this common namespace while owning their own
 * framing, modulation, timing, and capture pipelines.
 */
enum class SmokeSignalMedium {
    OPTICAL,
    ACOUSTIC,
}

/**
 * Transport-agnostic Layer 1 opaque packet captured by a SmokeSignals receiver.
 *
 * Mirrors the `Inertia::Components::SmokeSignals` boundary: payloads are opaque bytes without
 * application-level schema interpretation (odometry, device telemetry, etc. belong to higher
 * layers).
 */
interface SmokeSignalPacket {
    val medium: SmokeSignalMedium
    val payloadBytes: ByteArray
    val rawFrameBytes: ByteArray
    val linkCrcValid: Boolean
    val capturedAtEpochMs: Long

    val isValidPacket: Boolean
        get() = linkCrcValid
}

/**
 * High-level reception lifecycle state shared across SmokeSignals receiver pipelines.
 */
enum class ReceiverStatus {
    DISARMED,
    ARMED,
    SIGNAL_DETECTED,
    RECEIVING,
    CAPTURED,
    ERROR,
}

/**
 * Categorized notification kinds emitted by SmokeSignals receiver pipelines for UI feedback.
 */
enum class ScannerEventKind {
    PACKET_READ_OK,
    CRC_FAILED,
    FRAME_FAILED,
    TRACKING_LOST,
}

/**
 * Discrete UI notification event emitted by a SmokeSignals receiver pipeline.
 */
data class ScannerNotificationEvent(
    val id: Long,
    val kind: ScannerEventKind,
    val title: String,
    val detail: String,
    val timestampMs: Long,
)
