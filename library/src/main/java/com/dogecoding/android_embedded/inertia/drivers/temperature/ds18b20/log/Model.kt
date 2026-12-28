package com.dogecoding.android_embedded.inertia.drivers.temperature.ds18b20.log

object Model {
    const val LOG_TAG: Long = 1448521322L

    enum class LogCodeEnum(val value: Int) {
        None(0),
        NoPresence(1),
        NotReady(2),
        Checksum(3),
        InvalidReading(4),
        Transport(5),
        Busy(6),
        Timeout(7),
        Cancelled(8),
        InvalidConfiguration(9);

        companion object {
            fun fromInt(value: Int): LogCodeEnum? = entries.find { it.value == value }
        }
    }
}
