package com.dogecoding.android_embedded.uart_interface.codec

import com.dogecoding.android_embedded.inertia.components.core.checksum.Fletcher16

@OptIn(ExperimentalUnsignedTypes::class)
class UartCrc(private val key: UByteArray) {

    companion object {
        const val CRC: String = "Fletcher16"
    }

    private val fletcher = Fletcher16()


    fun crc(bytes: UByteArray, size: Int, offset: Int): UShort {
        fletcher.begin()
        fletcher.add(bytes = key, size = key.count(), offset = 0)
        fletcher.add(bytes = bytes, size = size, offset = offset)

        return fletcher.getFletcher()
    }
}
