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
