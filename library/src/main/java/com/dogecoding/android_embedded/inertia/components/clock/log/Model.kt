package com.dogecoding.android_embedded.inertia.components.clock.log

object Model {
    const val LOG_TAG: Long = 2597699578L

    enum class ClockResultEnum(val code: Int) {
        Success(0),
        NotRunning(1),
        InvalidConfiguration(2),
        AlreadyRunning(3),
        ResourceBusy(4),
        ReadFailed(5),
        SourceChanged(6),
        Overflow(7);

        companion object {
            fun fromInt(value: Int): ClockResultEnum? = entries.firstOrNull { it.code == value }
        }
    }
}
