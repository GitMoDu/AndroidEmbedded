package com.dogecoding.android_embedded.inertia.drivers.distance.vl6180x.log

object Model {
    const val LOG_TAG: Long = 1791638307L

    enum class RangeStatusEnum(val value: Int) {
        Valid(0),
        VcselContinuityTest(1),
        VcselWatchdogTest(2),
        VcselWatchdog(3),
        Pll1Lock(4),
        Pll2Lock(5),
        EarlyConvergenceEstimate(6),
        MaxConvergence(7),
        NoTargetIgnore(8),
        Reserved9(9),
        Reserved10(10),
        MaxSignalToNoiseRatio(11),
        RawRangingUnderflow(12),
        RawRangingOverflow(13),
        RangingUnderflow(14),
        RangingOverflow(15),
        NoReading(255);

        companion object {
            fun fromInt(value: Int) = entries.find { it.value == value }
        }
    }

    enum class LogCodeEnum {
        None,
        InvalidConfiguration,
        I2c,
        WrongModel,
        NotReady,
        Timeout,
        SensorStatus,
        Interrupt,
        UnexpectedReset,
        AddressChangeWhileRunning
    }
}
