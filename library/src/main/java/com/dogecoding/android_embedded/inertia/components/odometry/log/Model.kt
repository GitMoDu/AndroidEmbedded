package com.dogecoding.android_embedded.inertia.components.odometry.log

object Model {
    const val LOG_TAG: Long = 1056187761L

    enum class OdometryErrorEnum(val code: Int) {
        None(0),
        InvalidOdometryStartDate(1),
        SaveRequestFailed(2),
        SaveFailed(3),
        LoadFailed(4),
        UnsupportedVersion(5),
        InvalidRecord(6),
        MigrationFailed(7);

        companion object {
            fun fromInt(value: Int): OdometryErrorEnum? = entries.firstOrNull { it.code == value }
        }
    }
}
