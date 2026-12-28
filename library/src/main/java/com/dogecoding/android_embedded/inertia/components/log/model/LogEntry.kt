package com.dogecoding.android_embedded.inertia.components.log.model


import com.dogecoding.android_core.extension.getUIntLe

@OptIn(ExperimentalUnsignedTypes::class)
data class LogEntry(
    val tag: UInt,
    val instance: UByte,
    val type: LogType,
    val code: UByte,
    val value: UByte
) {
    fun toBinary(): ByteArray {
        val raw = tag.toInt()
        return byteArrayOf(
            (raw and 0xFF).toByte(),
            ((raw ushr 8) and 0xFF).toByte(),
            ((raw ushr 16) and 0xFF).toByte(),
            ((raw ushr 24) and 0xFF).toByte(),
            instance.toByte(),
            type.value.toByte(),
            code.toByte(),
            value.toByte(),
        )
    }

    companion object {
        const val SIZE = 8
        fun fromBinary(bytes: UByteArray, offset: Int = 0): LogEntry {
            return LogEntry(
                tag = bytes.getUIntLe(offset),
                instance = bytes[offset + 4],
                type = LogType.fromUByte(bytes[offset + 5]),
                code = bytes[offset + 6],
                value = bytes[offset + 7]
            )
        }

        fun fromBinary(bytes: ByteArray, offset: Int = 0): LogEntry {
            val tag = (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)
            return LogEntry(
                tag = tag.toUInt(),
                instance = (bytes[offset + 4].toInt() and 0xFF).toUByte(),
                type = LogType.fromUByte((bytes[offset + 5].toInt() and 0xFF).toUByte()),
                code = (bytes[offset + 6].toInt() and 0xFF).toUByte(),
                value = (bytes[offset + 7].toInt() and 0xFF).toUByte(),
            )
        }
    }
}

