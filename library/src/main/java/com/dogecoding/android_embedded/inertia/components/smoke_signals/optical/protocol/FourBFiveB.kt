package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

import com.dogecoding.android_embedded.micro_primitive.line_coding.FourBFiveBCodebook
import com.dogecoding.android_embedded.micro_primitive.line_coding.FourBFiveBCodec
import java.util.Locale

/**
 * Shared DC-balanced Direct-NRZ 4B/5B line coding mirroring
 * `Inertia::Components::SmokeSignals::Optical::ProtocolDetail::FourBFiveB` (backed by
 * `MicroPrimitive::LineCoding::FourBFiveB::Codec<BalancedCodebook>`), `LinkModel.h`,
 * `Discovery.h`, and `ParallelTransmitter.h` — SmokeSignals Optical v1.
 */
object FourBFiveB {
    const val INVALID_GROUP: Int = FourBFiveBCodebook.INVALID_SYMBOL
    const val TERMINATE_SYMBOL: Int = 16
    const val TERMINATE_GROUP: Int = 0x07 // 00111 — distinct from all 16 data codes

    /**
     * DC-balanced 4B/5B encoding table for nibbles `0x0..0xF`.
     * Weight 2 or 3, >= 2 transitions per code, max flat run <= 4 across any concatenation,
     * complement symmetry `ENCODE_TABLE[n xor 0xF] == ENCODE_TABLE[n] xor 0x1F`.
     */
    val ENCODE_TABLE: IntArray = intArrayOf(
        0x05, 0x06, 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E,
        0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x19, 0x1A,
    )

    /**
     * Balanced SmokeSignals 4B/5B codebook implementing [FourBFiveBCodebook].
     */
    object BalancedCodebook : FourBFiveBCodebook {
        private val DECODE_TABLE: IntArray = IntArray(32) { FourBFiveBCodebook.INVALID_SYMBOL }.apply {
            for (nibble in ENCODE_TABLE.indices) {
                this[ENCODE_TABLE[nibble]] = nibble
            }
        }

        override fun encodeSymbol(nibble: Int): Int = ENCODE_TABLE[nibble and 0x0F]

        override fun decodeSymbol(symbol: Int): Int =
            if (symbol in 0..31) DECODE_TABLE[symbol] else FourBFiveBCodebook.INVALID_SYMBOL
    }

    /** Packed 4B/5B codec using [BalancedCodebook], matching `MicroPrimitive::LineCoding::FourBFiveB::Codec<BalancedCodebook>`. */
    val codec: FourBFiveBCodec = FourBFiveBCodec(BalancedCodebook)

    fun encodeNibble(nibble: Int): Int = codec.encodeNibble(nibble)

    fun encodeSymbol(symbol: Int): Int =
        if (symbol == TERMINATE_SYMBOL) TERMINATE_GROUP else encodeNibble(symbol)

    fun decodeGroup(group5: Int): Int {
        if (group5 == TERMINATE_GROUP) return TERMINATE_SYMBOL
        return codec.decodeSymbol(group5)
    }

    fun getBit(bytes: ByteArray, cellIndex: Int): Boolean {
        val byteVal = bytes[cellIndex / 10].toInt() and 0xFF
        val cellInByte = cellIndex % 10
        val nibble = if (cellInByte < 5) (byteVal ushr 4) else (byteVal and 0x0F)
        val group5 = encodeNibble(nibble)
        return (group5 and (0x10 ushr (cellIndex % 5))) != 0
    }

    /**
     * Total 5-cell groups required for [frameByteCount] bytes across [streamCount] streams,
     * including the mandatory out-of-band `T` termination (either filling unused trailing streams
     * of the final group or occupying 1 final all-`T` group when exact).
     */
    fun parallelGroupCount(frameByteCount: Int, streamCount: Int): Int {
        require(DiscoveryProtocol.isSupportedStreamCount(streamCount)) {
            "Unsupported stream count: $streamCount"
        }
        return (frameByteCount * 2) / streamCount + 1
    }

    fun parallelCellCount(frameByteCount: Int, streamCount: Int): Int =
        parallelGroupCount(frameByteCount, streamCount) * DiscoveryProtocol.CELLS_PER_GROUP

    /**
     * Extracts the [streamCount] symbols (`0..15` data nibbles or [TERMINATE_SYMBOL]) for
     * [groupIndex] in nibble-per-stream order (high nibble first per byte).
     */
    fun extractGroupStreamSymbols(
        frameBytes: ByteArray,
        streamCount: Int,
        groupIndex: Int,
    ): IntArray {
        require(DiscoveryProtocol.isSupportedStreamCount(streamCount)) {
            "Unsupported stream count: $streamCount"
        }
        val totalNibbles = frameBytes.size * 2
        val baseNibble = groupIndex * streamCount
        return IntArray(streamCount) { stream ->
            val nibbleIndex = baseNibble + stream
            if (nibbleIndex >= totalNibbles) {
                TERMINATE_SYMBOL
            } else {
                val b = frameBytes[nibbleIndex ushr 1].toInt() and 0xFF
                if ((nibbleIndex and 1) == 0) (b ushr 4) else (b and 0x0F)
            }
        }
    }

    /**
     * Encodes [frameBytes] (including mandatory `T` termination) into Direct-NRZ levels for
     * [streamCount] parallel streams (`levels[stream][cell]`).
     */
    fun encodeParallelLevels(
        frameBytes: ByteArray,
        streamCount: Int,
    ): Array<BooleanArray> {
        require(DiscoveryProtocol.isSupportedStreamCount(streamCount)) {
            "Unsupported stream count: $streamCount"
        }
        val groups = parallelGroupCount(frameBytes.size, streamCount)
        val totalCells = groups * DiscoveryProtocol.CELLS_PER_GROUP
        val streams = Array(streamCount) { BooleanArray(totalCells) }

        for (g in 0 until groups) {
            val symbols = extractGroupStreamSymbols(frameBytes, streamCount, g)
            for (s in 0 until streamCount) {
                val code5 = encodeSymbol(symbols[s])
                val cellBase = g * DiscoveryProtocol.CELLS_PER_GROUP
                for (bitIdx in 0 until DiscoveryProtocol.CELLS_PER_GROUP) {
                    streams[s][cellBase + bitIdx] = (code5 and (0x10 ushr bitIdx)) != 0
                }
            }
        }
        return streams
    }

    /**
     * Encodes [frameBytes] (including mandatory `T` termination) into Direct-NRZ levels for a
     * single monochrome stream.
     */
    fun encodeMonochromeLevels(frameBytes: ByteArray): BooleanArray =
        encodeParallelLevels(frameBytes, streamCount = 1)[0]

    /**
     * Encodes [frameBytes] (including mandatory `T` termination) into per-region 3-bit RGB masks
     * (`bit 2 = R`, `bit 1 = G`, `bit 0 = B`) for an RGB profile with [regionCount] physical
     * regions (`3 * regionCount` streams). Returns `masks[region][cell]`.
     */
    fun encodeParallelRgbMasks(
        frameBytes: ByteArray,
        regionCount: Int,
    ): Array<IntArray> {
        require(DiscoveryProtocol.isSupportedLaneCount(regionCount)) {
            "Unsupported RGB region count: $regionCount"
        }
        val streams = encodeParallelLevels(
            frameBytes = frameBytes,
            streamCount = regionCount * DiscoveryProtocol.RGB_CHANNELS_PER_REGION,
        )
        val totalCells = streams[0].size
        return Array(regionCount) { region ->
            val rStream = streams[region * 3]
            val gStream = streams[region * 3 + 1]
            val bStream = streams[region * 3 + 2]
            IntArray(totalCells) { cell ->
                (if (rStream[cell]) 4 else 0) or
                    (if (gStream[cell]) 2 else 0) or
                    (if (bStream[cell]) 1 else 0)
            }
        }
    }
}

enum class OpticalProfile(
    val laneCount: Int,
    val laneLog2: Int,
    val modeByte: Int,
    val nominalBitsPerSecond: Int,
    val label: String,
    val displayName: String,
    val isRgb: Boolean = false,
) {
    LANES_1(
        laneCount = 1,
        laneLog2 = 0,
        modeByte = 0x00,
        nominalBitsPerSecond = 32,
        label = "1-Lane",
        displayName = "1-Lane 4B/5B (32 bps)",
        isRgb = false,
    ),
    LANES_2(
        laneCount = 2,
        laneLog2 = 1,
        modeByte = 0x01,
        nominalBitsPerSecond = 64,
        label = "2-Lane",
        displayName = "2-Lane 4B/5B (64 bps)",
        isRgb = false,
    ),
    LANES_4(
        laneCount = 4,
        laneLog2 = 2,
        modeByte = 0x02,
        nominalBitsPerSecond = 128,
        label = "4-Lane",
        displayName = "4-Lane 4B/5B (128 bps)",
        isRgb = false,
    ),
    LANES_8(
        laneCount = 8,
        laneLog2 = 3,
        modeByte = 0x03,
        nominalBitsPerSecond = 256,
        label = "8-Lane",
        displayName = "8-Lane 4B/5B (256 bps)",
        isRgb = false,
    ),
    LANES_16(
        laneCount = 16,
        laneLog2 = 4,
        modeByte = 0x04,
        nominalBitsPerSecond = 512,
        label = "16-Lane",
        displayName = "16-Lane 4B/5B (512 bps)",
        isRgb = false,
    ),
    LANES_32(
        laneCount = 32,
        laneLog2 = 5,
        modeByte = 0x05,
        nominalBitsPerSecond = 1024,
        label = "32-Lane",
        displayName = "32-Lane 4B/5B (1024 bps)",
        isRgb = false,
    ),
    LANES_64(
        laneCount = 64,
        laneLog2 = 6,
        modeByte = 0x06,
        nominalBitsPerSecond = 2048,
        label = "64-Lane",
        displayName = "64-Lane 4B/5B (2048 bps)",
        isRgb = false,
    ),
    RGB_1(
        laneCount = 1,
        laneLog2 = 0,
        modeByte = 0x08,
        nominalBitsPerSecond = 96,
        label = "1-RGB",
        displayName = "1-Region RGB 4B/5B (96 bps)",
        isRgb = true,
    ),
    RGB_2(
        laneCount = 2,
        laneLog2 = 1,
        modeByte = 0x09,
        nominalBitsPerSecond = 192,
        label = "2-RGB",
        displayName = "2-Region RGB 4B/5B (192 bps)",
        isRgb = true,
    ),
    RGB_4(
        laneCount = 4,
        laneLog2 = 2,
        modeByte = 0x0A,
        nominalBitsPerSecond = 384,
        label = "4-RGB",
        displayName = "4-Region RGB 4B/5B (384 bps)",
        isRgb = true,
    ),
    RGB_8(
        laneCount = 8,
        laneLog2 = 3,
        modeByte = 0x0B,
        nominalBitsPerSecond = 768,
        label = "8-RGB",
        displayName = "8-Region RGB 4B/5B (768 bps)",
        isRgb = true,
    ),
    RGB_16(
        laneCount = 16,
        laneLog2 = 4,
        modeByte = 0x0C,
        nominalBitsPerSecond = 1536,
        label = "16-RGB",
        displayName = "16-Region RGB 4B/5B (1536 bps)",
        isRgb = true,
    ),
    RGB_32(
        laneCount = 32,
        laneLog2 = 5,
        modeByte = 0x0D,
        nominalBitsPerSecond = 3072,
        label = "32-RGB",
        displayName = "32-Region RGB 4B/5B (3072 bps)",
        isRgb = true,
    ),
    RGB_64(
        laneCount = 64,
        laneLog2 = 6,
        modeByte = 0x0E,
        nominalBitsPerSecond = 6144,
        label = "64-RGB",
        displayName = "64-Region RGB 4B/5B (6144 bps)",
        isRgb = true,
    ),
    ;

    val profileId: Int
        get() = modeByte

    val channelsPerRegion: Int
        get() = if (isRgb) DiscoveryProtocol.RGB_CHANNELS_PER_REGION else 1

    val streamCount: Int
        get() = laneCount * channelsPerRegion

    val isMonochrome: Boolean
        get() = laneCount == 1 && !isRgb

    companion object {
        fun fromModeByte(modeByte: Int): OpticalProfile? =
            entries.firstOrNull { it.modeByte == (modeByte and 0x0F) }

        fun fromProfileId(profileId: Int): OpticalProfile? =
            if (profileId in 0..15) entries.firstOrNull { it.modeByte == profileId } else null

        fun fromLaneCount(laneCount: Int, isRgb: Boolean = false): OpticalProfile? =
            entries.firstOrNull { it.laneCount == laneCount && it.isRgb == isRgb }
    }
}

data class DiscoveryDescriptor(
    val version: Int,
    val profileId: Int,
    val profile: OpticalProfile,
) {
    val modeByte: Int
        get() = profileId

    val laneCount: Int
        get() = profile.laneCount

    val isRgb: Boolean
        get() = profile.isRgb

    val streamCount: Int
        get() = profile.streamCount
}

object DiscoveryProtocol {
    const val VERSION: Int = 1
    const val MAX_LANE_LOG2: Int = 6
    const val MAX_LANE_COUNT: Int = 64
    const val RGB_CHANNELS_PER_REGION: Int = 3
    const val MAX_STREAM_COUNT: Int = MAX_LANE_COUNT * RGB_CHANNELS_PER_REGION

    const val CELL_PERIOD_US: Long = 25_000L
    const val CELL_PERIOD_NS: Long = CELL_PERIOD_US * 1_000L
    const val PAYLOAD_HANDOVER_US: Long = 50_000L
    const val PAYLOAD_HANDOVER_NS: Long = PAYLOAD_HANDOVER_US * 1_000L
    const val TRAILING_PAUSE_US: Long = 50_000L
    const val TRAILING_PAUSE_NS: Long = TRAILING_PAUSE_US * 1_000L
    const val DATA_IDLE_TIMEOUT_US: Long = 250_000L
    const val DATA_IDLE_TIMEOUT_NS: Long = DATA_IDLE_TIMEOUT_US * 1_000L

    /** Sync alternating cells before version hold: `1 0 1 0` (2 pairs = 4 cells). */
    const val SYNC_TOGGLE_CELLS: Int = 4
    /** v1 prefix: `1 0 1 0 1 1 0` (7 cells = 175 ms). */
    const val PREFIX_CELLS: Int = 7
    /** v1 profile: 1 balanced 4B/5B nibble (5 cells = 125 ms). */
    const val PROFILE_CELLS: Int = 5
    const val ENCODED_CELLS: Int = PREFIX_CELLS + PROFILE_CELLS // 12 cells = 300 ms

    const val CELLS_PER_GROUP: Int = 5
    const val BITS_PER_GROUP_PER_LANE: Int = 4

    val SUPPORTED_LANE_COUNTS: IntArray = intArrayOf(1, 2, 4, 8, 16, 32, 64)

    /**
     * Looping 3-bit RGB masks (`R=4, G=2, B=1`) consumed on each HIGH cell during RGB discovery:
     * `W(7), Y(6), C(3), M(5), G(2), R(4), B(1)`.
     */
    val RGB_DISCOVERY_HIGH_MASKS: IntArray = intArrayOf(7, 6, 3, 5, 2, 4, 1)

    fun isSupportedLaneCount(laneCount: Int): Boolean =
        laneCount in 1..MAX_LANE_COUNT && (laneCount and (laneCount - 1)) == 0

    fun isSupportedStreamCount(streamCount: Int): Boolean =
        isSupportedLaneCount(streamCount) ||
            (streamCount % RGB_CHANNELS_PER_REGION == 0 &&
                isSupportedLaneCount(streamCount / RGB_CHANNELS_PER_REGION))

    fun nominalDurationUs(frameBytes: Int, streamCount: Int): Long =
        PAYLOAD_HANDOVER_US + TRAILING_PAUSE_US +
            (ENCODED_CELLS + FourBFiveB.parallelCellCount(frameBytes, streamCount).toLong()) * CELL_PERIOD_US

    fun nominalDurationUs(frameBytes: Int, profile: OpticalProfile): Long =
        nominalDurationUs(frameBytes, profile.streamCount)

    sealed interface ValidationResult {
        data class Valid(val descriptor: DiscoveryDescriptor) : ValidationResult
        data class Invalid(val reason: String) : ValidationResult
    }

    fun validateProfile(version: Int, profileId: Int): ValidationResult {
        if (version != VERSION) {
            return ValidationResult.Invalid(
                String.format(
                    Locale.US,
                    "Unsupported discovery version %d (expected v%d)",
                    version,
                    VERSION,
                ),
            )
        }
        val profile = OpticalProfile.fromProfileId(profileId)
            ?: return ValidationResult.Invalid(
                String.format(
                    Locale.US,
                    "Reserved or invalid discovery v%d profile 0x%X",
                    VERSION,
                    profileId,
                ),
            )
        return ValidationResult.Valid(
            DiscoveryDescriptor(
                version = version,
                profileId = profileId,
                profile = profile,
            ),
        )
    }

    /**
     * Encodes the Direct-NRZ discovery cell levels for [profile] and [version]:
     * `1 0 1 0` + `1 × (version + 1)` + `0` + 5-cell balanced 4B/5B profile nibble.
     * For v1, this is 12 cells: `[1, 0, 1, 0, 1, 1, 0]` + 5 profile cells.
     */
    fun encodeDiscoveryLevels(
        profile: OpticalProfile,
        version: Int = VERSION,
        extraSyncPairs: Int = 0,
    ): BooleanArray {
        require(version >= 1) { "Discovery version must be >= 1" }
        require(extraSyncPairs >= 0) { "extraSyncPairs must be >= 0" }
        val baseSyncPairs = SYNC_TOGGLE_CELLS / 2
        val prefixLen = SYNC_TOGGLE_CELLS + extraSyncPairs * 2 + (version + 1) + 1
        val levels = BooleanArray(prefixLen + PROFILE_CELLS)
        var idx = 0
        repeat(baseSyncPairs + extraSyncPairs) {
            levels[idx++] = true
            levels[idx++] = false
        }
        repeat(version + 1) {
            levels[idx++] = true
        }
        levels[idx++] = false
        val code5 = FourBFiveB.encodeNibble(profile.profileId)
        for (bitIdx in 0 until PROFILE_CELLS) {
            levels[idx++] = (code5 and (0x10 ushr bitIdx)) != 0
        }
        return levels
    }

    /**
     * Encodes the per-cell 3-bit RGB masks for an RGB discovery sequence (`0` for LOW cells;
     * cycling `W(7), Y(6), C(3), M(5), G(2), R(4), B(1)` on every HIGH cell).
     */
    fun encodeDiscoveryRgbMasks(
        profile: OpticalProfile,
        version: Int = VERSION,
        extraSyncPairs: Int = 0,
    ): IntArray {
        val levels = encodeDiscoveryLevels(profile, version, extraSyncPairs)
        val masks = IntArray(levels.size)
        var colorIdx = 0
        for (cell in levels.indices) {
            if (levels[cell]) {
                masks[cell] = RGB_DISCOVERY_HIGH_MASKS[colorIdx]
                colorIdx = (colorIdx + 1) % RGB_DISCOVERY_HIGH_MASKS.size
            } else {
                masks[cell] = 0
            }
        }
        return masks
    }
}
