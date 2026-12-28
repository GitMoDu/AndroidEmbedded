package com.dogecoding.android_embedded.sample.smokesignals.optical

import com.dogecoding.android_embedded.inertia.components.compact_field_stream.CfsConcept
import com.dogecoding.android_embedded.inertia.components.compact_field_stream.CfsNumeric
import com.dogecoding.android_embedded.inertia.components.compact_field_stream.CompactFieldStreamEncoder
import com.dogecoding.android_embedded.inertia.components.compact_field_stream.documents.CfsErrorReport
import com.dogecoding.android_embedded.inertia.components.clock.log.Model as ClockLogModel
import com.dogecoding.android_embedded.inertia.components.log.model.LogEntry
import com.dogecoding.android_embedded.inertia.components.log.model.LogType
import com.dogecoding.android_embedded.inertia.components.odometry.log.Model as OdometryLogModel
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.DiscoveryProtocol
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.FourBFiveB
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.OpticalProfile
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.OpticalProtocol
import java.util.Locale

/**
 * Current phase of a 1-lane monochrome (`0x00`) SmokeSignals Optical v1 flash transmission.
 */
enum class TransmitPhase(val label: String) {
    IDLE("IDLE"),
    PRE_PAUSE("READY"),
    DISCOVERY("DISCOVERY"),
    HANDOVER("HANDOVER"),
    PAYLOAD("PAYLOAD"),
    TRAILING_PAUSE("TRAILING"),
    INTER_BURST_PAUSE("PAUSE"),
}

/**
 * Single timed optical output state inside an encoded 1-lane burst.
 */
data class OpticalWaveformSegment(
    val startOffsetNs: Long,
    val durationNs: Long,
    val levelHigh: Boolean,
    val phase: TransmitPhase,
    val cellIndex: Int,
) {
    val endOffsetNs: Long
        get() = startOffsetNs + durationNs
}

/**
 * Coalesced physical level transition used to inspect or drive an LED without redundant toggles.
 */
data class OpticalLevelTransition(
    val offsetNs: Long,
    val levelHigh: Boolean,
)

/**
 * Complete Discovery v1 + 1-lane (`0x00`) Direct-NRZ 4B/5B waveform for a single SmokeSignals Optical v1 burst.
 */
data class OpticalBurstWaveform(
    val wireBytes: ByteArray,
    val discoveryCells: Int,
    val payloadCells: Int,
    val segments: List<OpticalWaveformSegment>,
    val totalDurationNs: Long,
) {
    val totalCells: Int
        get() = discoveryCells + payloadCells

    val totalDurationMs: Long
        get() = totalDurationNs / 1_000_000L

    /**
     * Evaluates the ideal logical light level at [offsetNs] from the start of the burst.
     * Returns `false` outside `[0, totalDurationNs)`.
     */
    fun levelAt(offsetNs: Long): Boolean {
        if (offsetNs < 0L || offsetNs >= totalDurationNs || segments.isEmpty()) return false
        var lo = 0
        var hi = segments.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val seg = segments[mid]
            when {
                offsetNs < seg.startOffsetNs -> hi = mid - 1
                offsetNs >= seg.endOffsetNs -> lo = mid + 1
                else -> return seg.levelHigh
            }
        }
        return false
    }

    /**
     * Returns only the timestamps where the physical light state changes, starting from `false`.
     */
    fun coalescedTransitions(): List<OpticalLevelTransition> {
        val result = ArrayList<OpticalLevelTransition>()
        var currentLevel = false
        for (seg in segments) {
            if (seg.levelHigh != currentLevel) {
                result.add(OpticalLevelTransition(offsetNs = seg.startOffsetNs, levelHigh = seg.levelHigh))
                currentLevel = seg.levelHigh
            }
        }
        if (currentLevel) {
            result.add(OpticalLevelTransition(offsetNs = totalDurationNs, levelHigh = false))
        }
        return result
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OpticalBurstWaveform) return false
        return wireBytes.contentEquals(other.wireBytes) &&
            discoveryCells == other.discoveryCells &&
            payloadCells == other.payloadCells &&
            segments == other.segments &&
            totalDurationNs == other.totalDurationNs
    }

    override fun hashCode(): Int {
        var result = wireBytes.contentHashCode()
        result = 31 * result + discoveryCells
        result = 31 * result + payloadCells
        result = 31 * result + segments.hashCode()
        result = 31 * result + totalDurationNs.hashCode()
        return result
    }
}

/**
 * Pure-Kotlin encoder that builds wire-exact `Inertia::Components::SmokeSignals::Optical` v1 Layer 1 frames
 * and converts them into timed 1-lane monochrome (`0x00`) Discovery v1 + Direct-NRZ 4B/5B waveforms
 * suitable for driving a phone's rear camera flash (torch).
 */
object OpticalBurstEncoder {

    /**
     * Encodes wire-format SmokeSignals Optical v1 frame bytes (`[payload][Fletcher-16 LE]` from
     * [OpticalProtocol.encodeFrameBytes]) into a timed 1-lane monochrome Discovery v1 waveform:
     * 1. 12 discovery cells (`1 0 1 0 1 1 0` + 5-cell profile `0x0`) @ 50 ms/cell
     * 2. 100 ms LOW handover guard (`PAYLOAD_HANDOVER_NS`)
     * 3. `(wireBytes.size * 2 + 1) * 5` Direct-NRZ 4B/5B payload + `T` cells @ 50 ms/cell
     * 4. 100 ms LOW trailing pause (`TRAILING_PAUSE_NS`)
     */
    fun encodeMonochromeBurst(
        wireBytes: ByteArray,
        cellPeriodNs: Long = DiscoveryProtocol.CELL_PERIOD_NS,
        handoverNs: Long = DiscoveryProtocol.PAYLOAD_HANDOVER_NS,
        trailingPauseNs: Long = DiscoveryProtocol.TRAILING_PAUSE_NS,
    ): OpticalBurstWaveform {
        require(wireBytes.isNotEmpty()) { "Wire frame bytes must not be empty" }
        require(cellPeriodNs > 0L) { "cellPeriodNs must be positive" }

        val discoveryLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_1)
        val payloadLevels = FourBFiveB.encodeMonochromeLevels(wireBytes)

        val segments = ArrayList<OpticalWaveformSegment>(discoveryLevels.size + payloadLevels.size + 2)
        var cursorNs = 0L
        var cellCounter = 0

        for (level in discoveryLevels) {
            segments.add(
                OpticalWaveformSegment(
                    startOffsetNs = cursorNs,
                    durationNs = cellPeriodNs,
                    levelHigh = level,
                    phase = TransmitPhase.DISCOVERY,
                    cellIndex = cellCounter++,
                ),
            )
            cursorNs += cellPeriodNs
        }

        if (handoverNs > 0L) {
            segments.add(
                OpticalWaveformSegment(
                    startOffsetNs = cursorNs,
                    durationNs = handoverNs,
                    levelHigh = false,
                    phase = TransmitPhase.HANDOVER,
                    cellIndex = cellCounter,
                ),
            )
            cursorNs += handoverNs
        }

        for (level in payloadLevels) {
            segments.add(
                OpticalWaveformSegment(
                    startOffsetNs = cursorNs,
                    durationNs = cellPeriodNs,
                    levelHigh = level,
                    phase = TransmitPhase.PAYLOAD,
                    cellIndex = cellCounter++,
                ),
            )
            cursorNs += cellPeriodNs
        }

        if (trailingPauseNs > 0L) {
            segments.add(
                OpticalWaveformSegment(
                    startOffsetNs = cursorNs,
                    durationNs = trailingPauseNs,
                    levelHigh = false,
                    phase = TransmitPhase.TRAILING_PAUSE,
                    cellIndex = cellCounter,
                ),
            )
            cursorNs += trailingPauseNs
        }

        return OpticalBurstWaveform(
            wireBytes = wireBytes.copyOf(),
            discoveryCells = discoveryLevels.size,
            payloadCells = payloadLevels.size,
            segments = segments,
            totalDurationNs = cursorNs,
        )
    }

    /**
     * Builds a sample CompactFieldStream v1 telemetry document matching Inertia's
     * `BufferedOutputTests` golden payload (`Odometer { Counter, DurationSeconds }`,
     * `TemperatureCentiKelvin`).
     */
    fun buildSampleCfsDocumentBytes(
        bootCounter: ULong = 42uL,
        upTimeSeconds: ULong = 300uL,
        temperatureCentiKelvin: ULong = 29815uL,
    ): ByteArray {
        val encoder = CompactFieldStreamEncoder()
        encoder.writeVersion(1uL)
        encoder.beginStructure(CfsConcept.ODOMETER)
        encoder.writeUnsigned(CfsNumeric.COUNTER, bootCounter)
        encoder.writeUnsigned(CfsNumeric.DURATION_SECONDS, upTimeSeconds)
        encoder.endStructure()
        encoder.writeUnsigned(CfsNumeric.TEMPERATURE_CENTI_KELVIN, temperatureCentiKelvin)
        encoder.finish()
        return encoder.toByteArray()
    }

    /**
     * Builds a sample CompactFieldStream v1 [CfsErrorReport] carrying compact Inertia
     * [LogEntry] faults (Odometry load failure + Clock read failure) for scanner verification.
     */
    fun buildSampleErrorReportBytes(): ByteArray =
        CfsErrorReport.encode(
            entries = listOf(
                LogEntry(
                    tag = OdometryLogModel.LOG_TAG.toUInt(),
                    instance = 0u,
                    type = LogType.Error,
                    code = OdometryLogModel.OdometryErrorEnum.LoadFailed.code.toUByte(),
                    value = 0u,
                ),
                LogEntry(
                    tag = ClockLogModel.LOG_TAG.toUInt(),
                    instance = 0u,
                    type = LogType.Error,
                    code = ClockLogModel.ClockResultEnum.ReadFailed.code.toUByte(),
                    value = 0u,
                ),
            ),
            deviceId = 42u,
            firmwareVersion = CfsErrorReport.FirmwareVersion(1uL, 0uL, 0uL),
            errorInfo = CfsErrorReport.ErrorInfo.of(
                boot = CfsErrorReport.BootError.ODOMETRY_FAILED,
                reset = CfsErrorReport.ResetCause.BROWN_OUT,
            ),
        )

    /**
     * Wraps an opaque Layer 1 payload into a SmokeSignals Optical v1 frame `[payload][Fletcher-16 LE]`
     * with validated bounds (`1..maxPayloadBytes`).
     */
    fun buildValidatedFrame(
        payloadBytes: ByteArray,
        maxPayloadBytes: Int = OpticalProtocol.DEFAULT_MAX_PAYLOAD_BYTES,
    ): ByteArray {
        require(payloadBytes.isNotEmpty()) {
            "Payload must not be empty (minimum 1 byte)"
        }
        require(payloadBytes.size <= maxPayloadBytes) {
            "Payload exceeds $maxPayloadBytes bytes (${payloadBytes.size} B)"
        }
        return OpticalProtocol.encodeFrameBytes(payloadBytes)
    }

    /**
     * Parses a user-entered hex string (accepting spaces, commas, colons, or `0x` prefixes)
     * into a [ByteArray]. Returns `null` if invalid.
     */
    fun parseHexBytes(input: String): ByteArray? {
        val cleaned = input
            .replace("0x", "", ignoreCase = true)
            .replace(Regex("[\\s,:-]+"), "")
        if (cleaned.isEmpty()) return ByteArray(0)
        if (cleaned.length % 2 != 0) return null
        val out = ByteArray(cleaned.length / 2)
        for (i in out.indices) {
            val byteVal = cleaned.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
            out[i] = byteVal.toByte()
        }
        return out
    }

    fun formatHex(bytes: ByteArray): String =
        bytes.joinToString(" ") { b -> String.format(Locale.US, "%02X", b.toInt() and 0xFF) }
}
