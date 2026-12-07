package com.dogecoding.android_embedded.inertia.components.odometry

import com.dogecoding.android_embedded.inertia.components.date_time.TextDate

/**
 * Mirrors `Inertia::Components::Odometry::OdometryBaseStruct`:
 * - `TextDateStruct OdometryStartDate` (4 bytes on packed/AVR layouts)
 * - `uint64_t BootCounter` (8 bytes)
 * - `uint64_t UpTimeSeconds` (8 bytes)
 */
data class OdometryBase(
    val startDate: TextDate,
    val bootCounter: ULong,
    val upTimeSeconds: ULong,
) {
    companion object {
        const val PACKED_BYTE_SIZE = 20
    }
}
