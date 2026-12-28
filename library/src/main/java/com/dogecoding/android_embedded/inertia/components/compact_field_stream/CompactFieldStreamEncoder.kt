package com.dogecoding.android_embedded.inertia.components.compact_field_stream

import com.dogecoding.android_embedded.inertia.components.log.model.LogEntry
import com.dogecoding.android_embedded.micro_primitive.encoding.sleb.Sleb128
import com.dogecoding.android_embedded.micro_primitive.encoding.uleb.Uleb128

/**
 * CompactFieldStream encoder mirroring `Inertia::Components::CompactFieldStream::Encoder`
 * (`Inertia/src/Components/CompactFieldStream/Codec.h`).
 *
 * Pass a positive [fixedCapacity] to enforce an exact maximum wire size (matching embedded
 * fixed-buffer semantics), or omit it for an automatically growing buffer.
 * Failed operations leave the encoded size and nesting depth unchanged.
 */
class CompactFieldStreamEncoder(
    private val fixedCapacity: Int? = null,
) {
    init {
        if (fixedCapacity != null) {
            require(fixedCapacity >= 0) { "Capacity must be non-negative: $fixedCapacity" }
        }
    }

    private var buffer: ByteArray = ByteArray(fixedCapacity ?: INITIAL_GROWABLE_CAPACITY)
    private var size: Int = 0
    private var depth: Int = 0
    private var hasVersion: Boolean = false
    private var finished: Boolean = false

    val encodedSize: Int
        get() = size

    val isFinished: Boolean
        get() = finished

    fun toByteArray(): ByteArray = buffer.copyOf(size)

    fun writeVersion(version: ULong): CfsResult {
        if (hasVersion) return CfsResult.INVALID_STATE
        val length = Uleb128.getEncodedSize(version)
        val capCheck = ensureCapacity(length)
        if (capCheck != CfsResult.SUCCESS) return capCheck
        val encoded = Uleb128.encode(version, buffer, size, length)
        if (!encoded.isSuccess) return CfsResult.INVALID_ARGUMENT
        size += length
        hasVersion = true
        return CfsResult.SUCCESS
    }

    fun writeMeta(code: CfsMeta): CfsResult {
        if (!hasVersion || finished) return CfsResult.INVALID_STATE
        if (code != CfsMeta.STRUCTURE_BEGIN &&
            code != CfsMeta.STRUCTURE_END &&
            code != CfsMeta.STRUCTURE_SEPARATOR
        ) {
            return CfsResult.INVALID_ARGUMENT
        }
        if ((code == CfsMeta.STRUCTURE_END || code == CfsMeta.STRUCTURE_SEPARATOR) && depth == 0) {
            return CfsResult.INVALID_STRUCTURE
        }
        val capCheck = ensureCapacity(1)
        if (capCheck != CfsResult.SUCCESS) return capCheck
        buffer[size++] = code.code.toByte()
        when (code) {
            CfsMeta.STRUCTURE_BEGIN -> depth++
            CfsMeta.STRUCTURE_END -> depth--
            else -> Unit
        }
        return CfsResult.SUCCESS
    }

    fun writeMeta(code: CfsMeta, parameter: ULong): CfsResult {
        if (!hasVersion || finished) return CfsResult.INVALID_STATE
        if (code != CfsMeta.STRUCTURE_BEGIN_ID) return CfsResult.INVALID_ARGUMENT
        val result = writeUnsignedValue(code.code, parameter)
        if (result == CfsResult.SUCCESS) {
            depth++
        }
        return result
    }

    fun beginStructure(): CfsResult = writeMeta(CfsMeta.STRUCTURE_BEGIN)

    fun beginStructure(conceptId: ULong): CfsResult = writeMeta(CfsMeta.STRUCTURE_BEGIN_ID, conceptId)

    fun beginStructure(concept: CfsConcept): CfsResult = beginStructure(concept.id)

    fun nextStructure(): CfsResult = writeMeta(CfsMeta.STRUCTURE_SEPARATOR)

    fun endStructure(): CfsResult = writeMeta(CfsMeta.STRUCTURE_END)

    fun writeUnsigned(code: Int, value: ULong): CfsResult {
        if (!hasVersion || finished) return CfsResult.INVALID_STATE
        if (!isValidScalarCode(code)) return CfsResult.INVALID_ARGUMENT
        return writeUnsignedValue(code, value)
    }

    fun writeUnsigned(code: CfsNumeric, value: ULong): CfsResult = writeUnsigned(code.code, value)

    fun writeSigned(code: Int, value: Long): CfsResult {
        if (!hasVersion || finished) return CfsResult.INVALID_STATE
        if (!isValidScalarCode(code)) return CfsResult.INVALID_ARGUMENT
        return writeSignedValue(code, value)
    }

    fun writeSigned(code: CfsNumeric, value: Long): CfsResult = writeSigned(code.code, value)

    fun writeBytes(code: Int, bytes: ByteArray): CfsResult =
        writeLengthDelimited(code, bytes)

    fun writeBytes(code: CfsNumeric, bytes: ByteArray): CfsResult =
        writeLengthDelimited(code.code, bytes)

    fun writeText(text: String): CfsResult = writeText(text.toByteArray(Charsets.UTF_8))

    fun writeText(utf8Bytes: ByteArray): CfsResult =
        writeLengthDelimited(CfsNumeric.UTF8.code, utf8Bytes)

    fun writeByteArray(bytes: ByteArray): CfsResult =
        writeLengthDelimited(CfsNumeric.BYTE_ARRAY.code, bytes)

    fun writeLogEntries(entries: List<LogEntry>): CfsResult {
        if (!hasVersion || finished) return CfsResult.INVALID_STATE
        if (entries.size > MAX_LOG_ENTRIES_PER_FIELD) return CfsResult.VALUE_OUT_OF_RANGE
        val payload = ByteArray(entries.size * LogEntry.SIZE)
        for (i in entries.indices) {
            val encoded = entries[i].toBinary()
            encoded.copyInto(payload, destinationOffset = i * LogEntry.SIZE)
        }
        return writeLengthDelimited(CfsNumeric.LOG_ENTRIES.code, payload)
    }

    fun writeLogEntry(entry: LogEntry): CfsResult =
        writeLogEntries(listOf(entry))

    @OptIn(ExperimentalUnsignedTypes::class)
    fun writeUnsignedLayout(code: Int, values: ULongArray): CfsResult {
        if (!hasVersion || finished) return CfsResult.INVALID_STATE
        val expected = CfsWireBand.fixedLayoutComponentCount(code)
        if (expected == 0 || values.size != expected) {
            return CfsResult.INVALID_ARGUMENT
        }
        val scratch = ByteArray(4 * Uleb128.MAX_ENCODED_SIZE)
        var length = 0
        for (value in values) {
            val encoded = Uleb128.encode(value, scratch, length, scratch.size - length)
            if (!encoded.isSuccess) return CfsResult.VALUE_OUT_OF_RANGE
            length += encoded.length
        }
        val capCheck = ensureCapacity(1 + length)
        if (capCheck != CfsResult.SUCCESS) return capCheck
        buffer[size] = code.toByte()
        scratch.copyInto(buffer, destinationOffset = size + 1, startIndex = 0, endIndex = length)
        size += 1 + length
        return CfsResult.SUCCESS
    }

    @OptIn(ExperimentalUnsignedTypes::class)
    fun writeUnsignedLayout(code: CfsNumeric, values: ULongArray): CfsResult =
        writeUnsignedLayout(code.code, values)

    fun writeSignedLayout(code: Int, values: LongArray): CfsResult {
        if (!hasVersion || finished) return CfsResult.INVALID_STATE
        val expected = CfsWireBand.fixedLayoutComponentCount(code)
        if (expected == 0 || values.size != expected) {
            return CfsResult.INVALID_ARGUMENT
        }
        val scratch = ByteArray(4 * Sleb128.MAX_ENCODED_SIZE)
        var length = 0
        for (value in values) {
            val encoded = Sleb128.encode(value, scratch, length, scratch.size - length)
            if (!encoded.isSuccess) return CfsResult.VALUE_OUT_OF_RANGE
            length += encoded.length
        }
        val capCheck = ensureCapacity(1 + length)
        if (capCheck != CfsResult.SUCCESS) return capCheck
        buffer[size] = code.toByte()
        scratch.copyInto(buffer, destinationOffset = size + 1, startIndex = 0, endIndex = length)
        size += 1 + length
        return CfsResult.SUCCESS
    }

    fun writeSignedLayout(code: CfsNumeric, values: LongArray): CfsResult =
        writeSignedLayout(code.code, values)

    fun finish(): CfsResult {
        if (!hasVersion || finished) return CfsResult.INVALID_STATE
        if (depth != 0) return CfsResult.INVALID_STRUCTURE
        finished = true
        return CfsResult.SUCCESS
    }

    private fun isValidScalarCode(code: Int): Boolean =
        CfsWireBand.isScalarCode(code)

    private fun writeUnsignedValue(code: Int, value: ULong): CfsResult {
        val length = Uleb128.getEncodedSize(value)
        val capCheck = ensureCapacity(1 + length)
        if (capCheck != CfsResult.SUCCESS) return capCheck
        val encoded = Uleb128.encode(value, buffer, size + 1, length)
        if (!encoded.isSuccess) return CfsResult.INVALID_ARGUMENT
        buffer[size] = code.toByte()
        size += 1 + length
        return CfsResult.SUCCESS
    }

    private fun writeSignedValue(code: Int, value: Long): CfsResult {
        val length = Sleb128.getEncodedSize(value)
        val capCheck = ensureCapacity(1 + length)
        if (capCheck != CfsResult.SUCCESS) return capCheck
        val encoded = Sleb128.encode(value, buffer, size + 1, length)
        if (!encoded.isSuccess) return CfsResult.INVALID_ARGUMENT
        buffer[size] = code.toByte()
        size += 1 + length
        return CfsResult.SUCCESS
    }

    private fun writeLengthDelimited(code: Int, bytes: ByteArray): CfsResult {
        if (!hasVersion || finished) return CfsResult.INVALID_STATE
        if (!CfsWireBand.isLengthDelimitedCode(code)) return CfsResult.INVALID_ARGUMENT
        if (bytes.size > MAX_LENGTH_DELIMITED_BYTES) return CfsResult.VALUE_OUT_OF_RANGE
        val capCheck = ensureCapacity(2 + bytes.size)
        if (capCheck != CfsResult.SUCCESS) return capCheck
        buffer[size] = code.toByte()
        buffer[size + 1] = bytes.size.toByte()
        if (bytes.isNotEmpty()) {
            bytes.copyInto(buffer, destinationOffset = size + 2)
        }
        size += 2 + bytes.size
        return CfsResult.SUCCESS
    }

    private fun ensureCapacity(required: Int): CfsResult {
        val needed = size + required
        val limit = fixedCapacity
        if (limit != null) {
            return if (needed <= limit) CfsResult.SUCCESS else CfsResult.BUFFER_TOO_SMALL
        }
        if (needed > buffer.size) {
            var newCapacity = if (buffer.isEmpty()) INITIAL_GROWABLE_CAPACITY else buffer.size
            while (newCapacity < needed) {
                newCapacity *= 2
            }
            buffer = buffer.copyOf(newCapacity)
        }
        return CfsResult.SUCCESS
    }

    companion object {
        const val MAX_LOG_ENTRIES_PER_FIELD = 255 / LogEntry.SIZE
        private const val INITIAL_GROWABLE_CAPACITY = 64
        private const val MAX_LENGTH_DELIMITED_BYTES = 255
    }
}
