package com.dogecoding.android_embedded.inertia.components.surface.value_pack.packs

import com.dogecoding.android_embedded.inertia.components.surface.value_pack.block.BlockPack14x4B7
import com.dogecoding.android_embedded.inertia.components.surface.value_pack.packs.ValueHelpers.Companion.FactorScale32
import com.dogecoding.android_embedded.inertia.components.surface.value_pack.packs.ValueHelpers.Companion.limitInt

/**
 * Implementations of the different codec variants for 14x4 packing.
 */
@OptIn(ExperimentalUnsignedTypes::class)
open class ValuePack14x4B7 : BlockPack14x4B7() {

    protected fun getUnsignedScaled(valueIndex: Int, minVal: Int, maxVal: Int): Int {
        val valueRange = (maxVal - minVal).toUInt()
        val decompressScale = FactorScale32.getFactor(valueRange, RAW_MAX)
        return minVal + FactorScale32.scale(decompressScale, getRaw(valueIndex).toUInt()).toInt()
    }

    protected fun setUnsignedScaled(valueIndex: Int, value: Int, minVal: Int, maxVal: Int) {
        val limited = limitInt(value, minVal, maxVal)
        val valueRange = (maxVal - minVal).toUInt()
        val compressScale = FactorScale32.getFactor(RAW_MAX, valueRange)
        val normalized = (limited - minVal).toUInt()
        setRaw(valueIndex, FactorScale32.scale(compressScale, normalized).toUByte())
    }

    protected fun getSignedScaled(valueIndex: Int, minVal: Int, maxVal: Int): Int =
        getUnsignedScaled(valueIndex, minVal, maxVal)

    protected fun setSignedScaled(valueIndex: Int, value: Int, minVal: Int, maxVal: Int) =
        setUnsignedScaled(valueIndex, value, minVal, maxVal)
}
