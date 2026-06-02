package com.dogecoding.android_embedded.inertia.components.surface.value_pack.block

import com.dogecoding.android_embedded.inertia.components.surface.value_pack.packs.ValueHelpers.Companion.requireValueIndex

/**
 * Packs 14 4-bit values into 7 bytes.
 */
@OptIn(ExperimentalUnsignedTypes::class)
open class BlockPack14x4B7 {
    val data = UByteArray(7)

    companion object {
        const val RAW_MAX = 0x0Fu
        const val SIGNED_MIN = -8
        const val SIGNED_MAX = 7
    }

    protected fun getRaw(valueIndex: Int): UByte {
        requireValueIndex(valueIndex, 13)
        val byteIndex = valueIndex / 2
        return if (valueIndex % 2 == 0) {
            (data[byteIndex].toUInt() shr 4).toUByte()
        } else {
            (data[byteIndex].toUInt() and 0x0Fu).toUByte()
        }
    }

    protected fun setRaw(valueIndex: Int, value: UByte) {
        requireValueIndex(valueIndex, 13)
        val byteIndex = valueIndex / 2
        val packed = value.toUInt() and 0x0Fu
        if (valueIndex % 2 == 0) {
            data[byteIndex] = ((data[byteIndex].toUInt() and 0x0Fu) or (packed shl 4)).toUByte()
        } else {
            data[byteIndex] = ((data[byteIndex].toUInt() and 0xF0u) or packed).toUByte()
        }
    }
}
