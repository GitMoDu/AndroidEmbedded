package com.dogecoding.android_embedded.micro_primitive.line_coding

/**
 * Codebook mapping 4-bit nibbles (`0x0..0xF`) to 5-bit line symbols (`0x00..0x1F`),
 * mirroring `MicroPrimitive::LineCoding::FourBFiveB` (`MicroPrimitive/src/LineCoding/FourBFiveB.h`).
 */
interface FourBFiveBCodebook {
    /** Encodes a 4-bit nibble (`0..15`) to its 5-bit codeword (`0..31`). */
    fun encodeSymbol(nibble: Int): Int

    /** Decodes a 5-bit codeword (`0..31`) to its 4-bit nibble (`0..15`), or [INVALID_SYMBOL] if invalid. */
    fun decodeSymbol(symbol: Int): Int

    companion object {
        const val INVALID_SYMBOL: Int = -1
    }
}

/**
 * Standard 4B/5B data codebook mirroring `MicroPrimitive::LineCoding::FourBFiveB::StandardCodebook`.
 * Control symbols are not emitted.
 */
object StandardFourBFiveBCodebook : FourBFiveBCodebook {
    private val ENCODE_TABLE: IntArray = intArrayOf(
        30, 9, 20, 21, 10, 11, 14, 15,
        18, 19, 22, 23, 26, 27, 28, 29,
    )

    private val DECODE_TABLE: IntArray = IntArray(32) { FourBFiveBCodebook.INVALID_SYMBOL }.apply {
        for (nibble in ENCODE_TABLE.indices) {
            this[ENCODE_TABLE[nibble]] = nibble
        }
    }

    override fun encodeSymbol(nibble: Int): Int = ENCODE_TABLE[nibble and 0x0F]

    override fun decodeSymbol(symbol: Int): Int =
        if (symbol in 0..31) DECODE_TABLE[symbol] else FourBFiveBCodebook.INVALID_SYMBOL
}

/**
 * Packed MSB-first 4B/5B line codec mirroring `MicroPrimitive::LineCoding::FourBFiveB::Codec<Codebook>`.
 *
 * Encodes bytes into packed MSB-first 5-bit symbols with zero padding in the trailing bits of
 * the final byte. Framing and physical signalling belong to higher-level transport layers.
 */
open class FourBFiveBCodec(
    private val codebook: FourBFiveBCodebook = StandardFourBFiveBCodebook,
) {
    fun encodeNibble(nibble: Int): Int = codebook.encodeSymbol(nibble and DATA_MASK)

    fun decodeSymbol(symbol: Int): Int =
        if (symbol in 0 until SYMBOL_COUNT) codebook.decodeSymbol(symbol) else FourBFiveBCodebook.INVALID_SYMBOL

    /**
     * Exact packed byte length produced when encoding [inputLength] raw bytes.
     */
    fun getEncodedBufferSize(inputLength: Int): Int {
        require(inputLength >= 0) { "inputLength must be non-negative: $inputLength" }
        val extra = inputLength / INPUT_BYTES_PER_BLOCK + if (inputLength % INPUT_BYTES_PER_BLOCK != 0) 1 else 0
        return inputLength + extra
    }

    /**
     * Encodes [data] into a packed MSB-first 4B/5B byte array with zero tail padding.
     */
    fun encode(data: ByteArray): ByteArray {
        val out = ByteArray(getEncodedBufferSize(data.size))
        var outIdx = 0
        var pending = 0
        var bits = 0
        for (b in data) {
            val unsigned = b.toInt() and 0xFF
            val symbols = (encodeNibble(unsigned ushr DATA_BITS) shl SYMBOL_BITS) or
                encodeNibble(unsigned and DATA_MASK)
            pending = (pending shl ENCODED_BITS_PER_BYTE) or symbols
            bits += ENCODED_BITS_PER_BYTE
            out[outIdx++] = ((pending ushr (bits - BYTE_BITS)) and 0xFF).toByte()
            bits -= BYTE_BITS
            if (bits == BYTE_BITS) {
                out[outIdx++] = (pending and 0xFF).toByte()
                bits = 0
            }
        }
        if (bits != 0) {
            out[outIdx] = ((pending shl (BYTE_BITS - bits)) and 0xFF).toByte()
        }
        return out
    }

    /**
     * Decodes a packed MSB-first 4B/5B byte array, rejecting invalid lengths (`length % 5 == 1`),
     * invalid 5-bit symbols, or non-zero tail padding bits. Returns `null` if invalid.
     */
    fun decode(encoded: ByteArray): ByteArray? {
        val rem = encoded.size % ENCODED_BYTES_PER_BLOCK
        // Whole payload bytes produce 0, 2, 3, or 4 tail bytes, never 1.
        if (rem == 1) return null
        val decodedLength = (encoded.size / ENCODED_BYTES_PER_BLOCK) * INPUT_BYTES_PER_BLOCK +
            if (rem == 0) 0 else rem - 1
        val out = ByteArray(decodedLength)

        var pending = 0
        var bits = 0
        var readIdx = 0
        for (i in 0 until decodedLength) {
            while (bits < ENCODED_BITS_PER_BYTE) {
                pending = (pending shl BYTE_BITS) or (encoded[readIdx++].toInt() and 0xFF)
                bits += BYTE_BITS
            }
            bits -= ENCODED_BITS_PER_BYTE
            val symbols = pending ushr bits
            val high = decodeSymbol((symbols ushr SYMBOL_BITS) and SYMBOL_MASK)
            val low = decodeSymbol(symbols and SYMBOL_MASK)
            if (high == FourBFiveBCodebook.INVALID_SYMBOL || low == FourBFiveBCodebook.INVALID_SYMBOL) {
                return null
            }
            out[i] = ((high shl DATA_BITS) or low).toByte()
        }
        if (bits != 0 && (pending and ((1 shl bits) - 1)) != 0) {
            return null
        }
        return out
    }

    companion object {
        const val DATA_BITS: Int = 4
        const val SYMBOL_BITS: Int = 5
        const val DATA_SYMBOL_COUNT: Int = 1 shl DATA_BITS
        const val SYMBOL_COUNT: Int = 1 shl SYMBOL_BITS
        const val DATA_MASK: Int = DATA_SYMBOL_COUNT - 1
        const val SYMBOL_MASK: Int = SYMBOL_COUNT - 1
        private const val BYTE_BITS: Int = 8
        private const val ENCODED_BITS_PER_BYTE: Int = 2 * SYMBOL_BITS
        private const val INPUT_BYTES_PER_BLOCK: Int = DATA_BITS
        private const val ENCODED_BYTES_PER_BLOCK: Int = SYMBOL_BITS

        val Standard: FourBFiveBCodec = FourBFiveBCodec(StandardFourBFiveBCodebook)
    }
}
