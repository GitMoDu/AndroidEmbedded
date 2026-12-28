package com.dogecoding.android_embedded.inertia.drivers.hardware_interface.one_wire.log

object Model {
    const val LOG_TAG: Long = 1099550834L
    const val BITBANG_CODE_OFFSET: Int = 16

    enum class OperationEnum(val value: Int) {
        Reset(0),
        WriteByte(1),
        ReadByte(2),
        ReadBit(3),
        WriteBit(4);

        companion object {
            fun fromInt(value: Int): OperationEnum? = entries.find { it.value == value }
        }
    }

    enum class ErrorEnum(val value: Int) {
        None(0),
        NotStarted(1),
        InvalidPin(2),
        NoPresence(3),
        StuckLow(4),
        Busy(5),
        Timeout(6),
        UnexpectedEcho(7),
        InvalidOperation(8),
        Cancelled(9);

        companion object {
            fun fromInt(value: Int): ErrorEnum? = entries.find { it.value == value }
        }
    }
}
