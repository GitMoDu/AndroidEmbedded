package com.dogecoding.android_embedded.sample.smokesignals.optical

import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.DiscoveryProtocol
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.FourBFiveB
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.OpticalProfile

/**
 * Single timed optical strip frame inside an encoded multi-lane monochrome or RGB burst.
 *
 * Each entry in [regionMasks] is a 3-bit RGB mask (`bit 2 = R`, `bit 1 = G`, `bit 0 = B`):
 * - `0` = OFF (black)
 * - `7` = WHITE (all channels ON; used for monochrome HIGH cells)
 * - `1..7` = Primary/secondary/white RGB states for RGB profiles (`0x08..0x0E`)
 */
data class OpticalStripFrame(
    val startOffsetNs: Long,
    val durationNs: Long,
    val regionMasks: IntArray,
    val phase: TransmitPhase,
    val cellIndex: Int,
) {
    val endOffsetNs: Long
        get() = startOffsetNs + durationNs

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OpticalStripFrame) return false
        return startOffsetNs == other.startOffsetNs &&
            durationNs == other.durationNs &&
            regionMasks.contentEquals(other.regionMasks) &&
            phase == other.phase &&
            cellIndex == other.cellIndex
    }

    override fun hashCode(): Int {
        var result = startOffsetNs.hashCode()
        result = 31 * result + durationNs.hashCode()
        result = 31 * result + regionMasks.contentHashCode()
        result = 31 * result + phase.hashCode()
        result = 31 * result + cellIndex
        return result
    }
}

/**
 * Complete Discovery v1 + parallel Direct-NRZ 4B/5B waveform for any [OpticalProfile]
 * (`0x00..0x06` monochrome 1..64 lanes, or `0x08..0x0E` RGB 1..64 regions).
 */
data class OpticalScreenStripWaveform(
    val profile: OpticalProfile,
    val wireBytes: ByteArray,
    val discoveryCells: Int,
    val payloadCells: Int,
    val frames: List<OpticalStripFrame>,
    val totalDurationNs: Long,
) {
    val regionCount: Int
        get() = profile.laneCount

    val totalCells: Int
        get() = discoveryCells + payloadCells

    val totalDurationMs: Long
        get() = totalDurationNs / 1_000_000L

    private val allOffMasks = IntArray(profile.laneCount)

    /**
     * Binary-searches the active [OpticalStripFrame] at [offsetNs] from burst start.
     * Returns `null` outside `[0, totalDurationNs)`.
     */
    fun frameAt(offsetNs: Long): OpticalStripFrame? {
        if (offsetNs < 0L || offsetNs >= totalDurationNs || frames.isEmpty()) return null
        var lo = 0
        var hi = frames.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val frame = frames[mid]
            when {
                offsetNs < frame.startOffsetNs -> hi = mid - 1
                offsetNs >= frame.endOffsetNs -> lo = mid + 1
                else -> return frame
            }
        }
        return null
    }

    /**
     * Returns the per-region 3-bit RGB masks at [offsetNs], or all-zero if outside the burst.
     */
    fun masksAt(offsetNs: Long): IntArray = frameAt(offsetNs)?.regionMasks ?: allOffMasks

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OpticalScreenStripWaveform) return false
        return profile == other.profile &&
            wireBytes.contentEquals(other.wireBytes) &&
            discoveryCells == other.discoveryCells &&
            payloadCells == other.payloadCells &&
            frames == other.frames &&
            totalDurationNs == other.totalDurationNs
    }

    override fun hashCode(): Int {
        var result = profile.hashCode()
        result = 31 * result + wireBytes.contentHashCode()
        result = 31 * result + discoveryCells
        result = 31 * result + payloadCells
        result = 31 * result + frames.hashCode()
        result = 31 * result + totalDurationNs.hashCode()
        return result
    }
}

/**
 * Pure-Kotlin encoder converting SmokeSignals Optical v1 wire frame bytes into a timed multi-region
 * Discovery v1 screen-strip waveform for any [OpticalProfile] (`0x00..0x0E`).
 */
object OpticalScreenStripEncoder {

    fun encode(
        profile: OpticalProfile,
        wireBytes: ByteArray,
        cellPeriodNs: Long = DiscoveryProtocol.CELL_PERIOD_NS,
        handoverNs: Long = DiscoveryProtocol.PAYLOAD_HANDOVER_NS,
        trailingPauseNs: Long = DiscoveryProtocol.TRAILING_PAUSE_NS,
    ): OpticalScreenStripWaveform {
        require(wireBytes.isNotEmpty()) { "Wire frame bytes must not be empty" }
        require(cellPeriodNs > 0L) { "cellPeriodNs must be positive" }

        val regionCount = profile.laneCount
        val allOff = IntArray(regionCount)
        var cursorNs = 0L
        var cellCounter = 0

        val frames: ArrayList<OpticalStripFrame>
        val discoveryCells: Int
        val payloadCells: Int

        if (profile.isRgb) {
            val discoveryMasks = DiscoveryProtocol.encodeDiscoveryRgbMasks(profile)
            val payloadRgb = FourBFiveB.encodeParallelRgbMasks(
                frameBytes = wireBytes,
                regionCount = regionCount,
            )
            discoveryCells = discoveryMasks.size
            payloadCells = payloadRgb[0].size
            frames = ArrayList(discoveryCells + payloadCells + 2)

            for (cell in 0 until discoveryCells) {
                val mask = discoveryMasks[cell]
                val row = if (mask == 0) allOff else IntArray(regionCount) { mask }
                frames.add(
                    OpticalStripFrame(
                        startOffsetNs = cursorNs,
                        durationNs = cellPeriodNs,
                        regionMasks = row,
                        phase = TransmitPhase.DISCOVERY,
                        cellIndex = cellCounter++,
                    ),
                )
                cursorNs += cellPeriodNs
            }

            if (handoverNs > 0L) {
                frames.add(
                    OpticalStripFrame(
                        startOffsetNs = cursorNs,
                        durationNs = handoverNs,
                        regionMasks = allOff,
                        phase = TransmitPhase.HANDOVER,
                        cellIndex = cellCounter,
                    ),
                )
                cursorNs += handoverNs
            }

            for (cell in 0 until payloadCells) {
                val row = IntArray(regionCount) { r -> payloadRgb[r][cell] }
                frames.add(
                    OpticalStripFrame(
                        startOffsetNs = cursorNs,
                        durationNs = cellPeriodNs,
                        regionMasks = row,
                        phase = TransmitPhase.PAYLOAD,
                        cellIndex = cellCounter++,
                    ),
                )
                cursorNs += cellPeriodNs
            }
        } else {
            val discoveryLevels = DiscoveryProtocol.encodeDiscoveryLevels(profile)
            val payloadLanes = FourBFiveB.encodeParallelLevels(
                frameBytes = wireBytes,
                streamCount = regionCount,
            )
            discoveryCells = discoveryLevels.size
            payloadCells = payloadLanes[0].size
            frames = ArrayList(discoveryCells + payloadCells + 2)
            val allOn = IntArray(regionCount) { 7 }

            for (cell in 0 until discoveryCells) {
                val row = if (discoveryLevels[cell]) allOn else allOff
                frames.add(
                    OpticalStripFrame(
                        startOffsetNs = cursorNs,
                        durationNs = cellPeriodNs,
                        regionMasks = row,
                        phase = TransmitPhase.DISCOVERY,
                        cellIndex = cellCounter++,
                    ),
                )
                cursorNs += cellPeriodNs
            }

            if (handoverNs > 0L) {
                frames.add(
                    OpticalStripFrame(
                        startOffsetNs = cursorNs,
                        durationNs = handoverNs,
                        regionMasks = allOff,
                        phase = TransmitPhase.HANDOVER,
                        cellIndex = cellCounter,
                    ),
                )
                cursorNs += handoverNs
            }

            for (cell in 0 until payloadCells) {
                val row = IntArray(regionCount) { r -> if (payloadLanes[r][cell]) 7 else 0 }
                frames.add(
                    OpticalStripFrame(
                        startOffsetNs = cursorNs,
                        durationNs = cellPeriodNs,
                        regionMasks = row,
                        phase = TransmitPhase.PAYLOAD,
                        cellIndex = cellCounter++,
                    ),
                )
                cursorNs += cellPeriodNs
            }
        }

        if (trailingPauseNs > 0L) {
            frames.add(
                OpticalStripFrame(
                    startOffsetNs = cursorNs,
                    durationNs = trailingPauseNs,
                    regionMasks = allOff,
                    phase = TransmitPhase.TRAILING_PAUSE,
                    cellIndex = cellCounter,
                ),
            )
            cursorNs += trailingPauseNs
        }

        return OpticalScreenStripWaveform(
            profile = profile,
            wireBytes = wireBytes.copyOf(),
            discoveryCells = discoveryCells,
            payloadCells = payloadCells,
            frames = frames,
            totalDurationNs = cursorNs,
        )
    }

    /**
     * Converts a 3-bit RGB mask (`bit 2 = R`, `bit 1 = G`, `bit 0 = B`) into an opaque ARGB color.
     */
    fun maskToColorInt(mask: Int): Int {
        val r = if ((mask and 4) != 0) 0xFF else 0x00
        val g = if ((mask and 2) != 0) 0xFF else 0x00
        val b = if ((mask and 1) != 0) 0xFF else 0x00
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}
