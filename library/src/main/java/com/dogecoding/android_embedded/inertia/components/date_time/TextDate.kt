package com.dogecoding.android_embedded.inertia.components.date_time

/**
 * Mirrors `Inertia::Components::DateTime::TextDateStruct` (`uint16_t Year; uint8_t Month; uint8_t Day;`).
 */
data class TextDate(
    val year: Int,
    val month: Int,
    val day: Int,
) {
    fun toIsoString(): String = "%04d-%02d-%02d".format(year, month, day)

    companion object {
        const val PACKED_BYTE_SIZE = 4
    }
}
