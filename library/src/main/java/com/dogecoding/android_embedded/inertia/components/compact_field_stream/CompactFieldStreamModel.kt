package com.dogecoding.android_embedded.inertia.components.compact_field_stream

/**
 * Wire model definitions mirroring `Inertia/src/Components/CompactFieldStream/Model.h`.
 */
object CompactFieldStreamConstants {
    const val LOG_TAG: UInt = 2574612882u
}

enum class CfsMeta(val code: Int) {
    STRUCTURE_BEGIN(0),
    STRUCTURE_END(1),
    STRUCTURE_SEPARATOR(2),
    STRUCTURE_BEGIN_ID(3);

    companion object {
        const val ENUM_COUNT: Int = 4

        fun fromCode(code: Int): CfsMeta? = entries.firstOrNull { it.code == code }
    }
}

/**
 * Wire-layout banding partitioning the 1-byte entry code space (`0..255`) by payload shape so
 * decoders can safely frame and skip unknown future codes without a schema table.
 *
 * Mirrors `Inertia::Components::CompactFieldStream::WireBand`.
 */
object CfsWireBand {
    // 0..7: Structural metadata markers (0..3 defined in v1; 4..7 reserved)
    const val META_BEGIN: Int = 0
    const val META_END: Int = 7

    // 8..15: Length-delimited byte payloads ([code][u8 length][0..255 bytes])
    const val BYTES_BEGIN: Int = 8
    const val BYTES_END: Int = 15

    // 16..23: Fixed 2-component varint layouts ([code][leb0][leb1])
    const val LAYOUT_2_BEGIN: Int = 16
    const val LAYOUT_2_END: Int = 23

    // 24..31: Fixed 3-component varint layouts ([code][leb0][leb1][leb2])
    const val LAYOUT_3_BEGIN: Int = 24
    const val LAYOUT_3_END: Int = 31

    // 32..39: Fixed 4-component varint layouts ([code][leb0][leb1][leb2][leb3])
    const val LAYOUT_4_BEGIN: Int = 32
    const val LAYOUT_4_END: Int = 39

    // 40..191: Standard single-varint scalars ([code][leb0])
    const val STANDARD_SCALAR_BEGIN: Int = 40
    const val STANDARD_SCALAR_END: Int = 191

    // 192..255: Consumer / application-private single-varint scalars ([code][leb0])
    const val CONSUMER_SCALAR_BEGIN: Int = 192
    const val CONSUMER_SCALAR_END: Int = 255

    // Concept ID wire-cost tiers (ULEB128 after CfsMeta.STRUCTURE_BEGIN_ID):
    //   0..127       (1 byte) : Hot standard core concepts (odometry, devices, buses, kinematics)
    //   128..4095    (2 bytes): Extended standard concepts (HVAC, environment, air quality)
    //   4096..16383  (2 bytes): Consumer / private concepts (12288 2-byte slots)
    //   >= 16384     (3+ bytes): Open consumer / hash-derived concepts
    const val STANDARD_CONCEPT_SHORT_END: ULong = 127uL
    const val STANDARD_CONCEPT_BEGIN: ULong = 128uL
    const val STANDARD_CONCEPT_END: ULong = 4095uL
    const val CONSUMER_CONCEPT_BEGIN: ULong = 4096uL

    fun isMetaCode(code: Int): Boolean = code in META_BEGIN..META_END

    fun isDefinedMetaCode(code: Int): Boolean = code in 0 until CfsMeta.ENUM_COUNT

    fun isLengthDelimitedCode(code: Int): Boolean = code in BYTES_BEGIN..BYTES_END

    fun fixedLayoutComponentCount(code: Int): Int = when (code) {
        in LAYOUT_2_BEGIN..LAYOUT_2_END -> 2
        in LAYOUT_3_BEGIN..LAYOUT_3_END -> 3
        in LAYOUT_4_BEGIN..LAYOUT_4_END -> 4
        else -> 0
    }

    fun isScalarCode(code: Int): Boolean = code in STANDARD_SCALAR_BEGIN..CONSUMER_SCALAR_END

    fun isConsumerScalarCode(code: Int): Boolean = code in CONSUMER_SCALAR_BEGIN..CONSUMER_SCALAR_END

    fun isConsumerConceptId(conceptId: ULong): Boolean = conceptId >= CONSUMER_CONCEPT_BEGIN
}

enum class CfsEntryType {
    INVALID,
    NUMERIC,
    META,
    LAYOUT,
    BYTES,
}

enum class CfsResult {
    SUCCESS,
    END,
    INVALID_ARGUMENT,
    BUFFER_TOO_SMALL,
    VALUE_OUT_OF_RANGE,
    TRUNCATED,
    INVALID_STRUCTURE,
    INVALID_STATE,
}

/**
 * One decoded CompactFieldStream entry.
 *
 * For [CfsEntryType.NUMERIC], [CfsEntryType.LAYOUT], and [CfsEntryType.BYTES],
 * [data] slices `[offset, offset + size)` in the backing buffer (without the entry code or length byte).
 */
class CfsEntry(
    val type: CfsEntryType = CfsEntryType.INVALID,
    val code: Int = 0,
    val parameter: ULong = 0uL,
    val data: ByteArray? = null,
    val offset: Int = 0,
    val size: Int = 0,
) {
    fun copyBytes(): ByteArray {
        val backing = data ?: return ByteArray(0)
        if (size <= 0) return ByteArray(0)
        return backing.copyOfRange(offset, offset + size)
    }

    fun decodeUtf8(): String = String(copyBytes(), Charsets.UTF_8)
}
