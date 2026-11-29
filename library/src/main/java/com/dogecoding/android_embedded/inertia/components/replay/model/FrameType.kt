package com.dogecoding.android_embedded.inertia.components.replay.model

enum class FrameType(val code: Byte) {
    SURFACE(0x01),
    LOG_RECORD(0x02),
    EVENT(0x03),
    CUSTOM(0xFF.toByte());

    companion object {
        fun fromCode(code: Byte): FrameType {
            return entries.firstOrNull { it.code == code } ?: CUSTOM
        }
    }
}
