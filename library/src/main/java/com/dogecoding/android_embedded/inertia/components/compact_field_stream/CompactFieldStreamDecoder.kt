package com.dogecoding.android_embedded.inertia.components.compact_field_stream

import com.dogecoding.android_embedded.inertia.components.log.model.LogEntry
import com.dogecoding.android_embedded.micro_primitive.encoding.sleb.Sleb128
import com.dogecoding.android_embedded.micro_primitive.encoding.uleb.Uleb128

/**
 * Streaming CompactFieldStream decoder mirroring `Inertia::Components::CompactFieldStream::Decoder`
 * (`Inertia/src/Components/CompactFieldStream/Codec.h`).
 *
 * Call [readVersion] once, then call [next] until [CfsResult.END].
 * Failed operations leave the decoder position and nesting depth unchanged.
 */
class CompactFieldStreamDecoder(
    private val buffer: ByteArray,
    private val startOffset: Int = 0,
    private val length: Int = buffer.size - startOffset,
) {
    private var offset: Int = 0
    private var depth: Int = 0
    private var hasVersion: Boolean = false

    data class VersionResult(
        val result: CfsResult,
        val version: ULong = 0uL,
    ) {
        val isSuccess: Boolean get() = result == CfsResult.SUCCESS
    }

    data class NextResult(
        val result: CfsResult,
        val entry: CfsEntry? = null,
    ) {
        val isSuccess: Boolean get() = result == CfsResult.SUCCESS
    }

    data class UnsignedResult(
        val result: CfsResult,
        val value: ULong = 0uL,
    ) {
        val isSuccess: Boolean get() = result == CfsResult.SUCCESS
    }

    data class SignedResult(
        val result: CfsResult,
        val value: Long = 0L,
    ) {
        val isSuccess: Boolean get() = result == CfsResult.SUCCESS
    }

    @OptIn(ExperimentalUnsignedTypes::class)
    data class UnsignedLayoutResult(
        val result: CfsResult,
        val values: ULongArray = ULongArray(0),
    ) {
        val isSuccess: Boolean get() = result == CfsResult.SUCCESS

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is UnsignedLayoutResult) return false
            return result == other.result && values.contentEquals(other.values)
        }

        override fun hashCode(): Int = 31 * result.hashCode() + values.contentHashCode()
    }

    data class SignedLayoutResult(
        val result: CfsResult,
        val values: LongArray = LongArray(0),
    ) {
        val isSuccess: Boolean get() = result == CfsResult.SUCCESS

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SignedLayoutResult) return false
            return result == other.result && values.contentEquals(other.values)
        }

        override fun hashCode(): Int = 31 * result.hashCode() + values.contentHashCode()
    }

    fun readVersion(): VersionResult {
        if (hasVersion) return VersionResult(CfsResult.INVALID_STATE)
        if (startOffset < 0 || length < 0 || startOffset > buffer.size || length > buffer.size - startOffset) {
            return VersionResult(CfsResult.INVALID_ARGUMENT)
        }
        val decoded = Uleb128.decode(buffer, startOffset, length)
        if (decoded.code == Uleb128.Status.TRUNCATED) return VersionResult(CfsResult.TRUNCATED)
        if (!decoded.isSuccess) return VersionResult(CfsResult.VALUE_OUT_OF_RANGE)
        offset = decoded.length
        hasVersion = true
        return VersionResult(CfsResult.SUCCESS, decoded.value)
    }

    fun next(): NextResult {
        if (!hasVersion) return NextResult(CfsResult.INVALID_STATE)
        if (offset == length) {
            return NextResult(if (depth == 0) CfsResult.END else CfsResult.TRUNCATED)
        }
        val absOffset = startOffset + offset
        val code = buffer[absOffset].toInt() and 0xFF

        if (CfsWireBand.isLengthDelimitedCode(code)) {
            val available = length - offset - 1
            if (available == 0) return NextResult(CfsResult.TRUNCATED)
            val byteLen = buffer[absOffset + 1].toInt() and 0xFF
            if (byteLen > available - 1) return NextResult(CfsResult.TRUNCATED)
            val entry = CfsEntry(
                type = CfsEntryType.BYTES,
                code = code,
                parameter = 0uL,
                data = buffer,
                offset = absOffset + 2,
                size = byteLen,
            )
            offset += 2 + byteLen
            return NextResult(CfsResult.SUCCESS, entry)
        }

        val layoutCount = CfsWireBand.fixedLayoutComponentCount(code)
        if (layoutCount != 0) {
            val dataOffset = absOffset + 1
            val available = length - offset - 1
            var totalSize = 0
            repeat(layoutCount) {
                val scanned = scanNumber(buffer, dataOffset + totalSize, available - totalSize)
                if (scanned.result != CfsResult.SUCCESS) return NextResult(scanned.result)
                totalSize += scanned.length
            }
            val entry = CfsEntry(
                type = CfsEntryType.LAYOUT,
                code = code,
                parameter = layoutCount.toULong(),
                data = buffer,
                offset = dataOffset,
                size = totalSize,
            )
            offset += 1 + totalSize
            return NextResult(CfsResult.SUCCESS, entry)
        }

        val isMeta = CfsWireBand.isMetaCode(code)
        if (isMeta && !CfsWireBand.isDefinedMetaCode(code)) {
            return NextResult(CfsResult.INVALID_ARGUMENT)
        }
        val isBegin = isMeta && (code == CfsMeta.STRUCTURE_BEGIN.code || code == CfsMeta.STRUCTURE_BEGIN_ID.code)
        if (isMeta &&
            (code == CfsMeta.STRUCTURE_END.code || code == CfsMeta.STRUCTURE_SEPARATOR.code) &&
            depth == 0
        ) {
            return NextResult(CfsResult.INVALID_STRUCTURE)
        }

        val hasPayload = !isMeta || code == CfsMeta.STRUCTURE_BEGIN_ID.code
        var payloadSize = 0
        var parameter = 0uL
        var dataRef: ByteArray? = null
        var dataOffset = 0

        if (hasPayload) {
            dataRef = buffer
            dataOffset = absOffset + 1
            val available = length - offset - 1
            if (isMeta) {
                val decoded = Uleb128.decode(buffer, dataOffset, available)
                if (decoded.code == Uleb128.Status.TRUNCATED) return NextResult(CfsResult.TRUNCATED)
                if (!decoded.isSuccess) return NextResult(CfsResult.VALUE_OUT_OF_RANGE)
                parameter = decoded.value
                payloadSize = decoded.length
            } else {
                val scanned = scanNumber(buffer, dataOffset, available)
                if (scanned.result != CfsResult.SUCCESS) return NextResult(scanned.result)
                payloadSize = scanned.length
            }
        }

        val entry = CfsEntry(
            type = if (isMeta) CfsEntryType.META else CfsEntryType.NUMERIC,
            code = code,
            parameter = parameter,
            data = dataRef,
            offset = dataOffset,
            size = payloadSize,
        )
        offset += 1 + payloadSize
        if (isBegin) {
            depth++
        } else if (isMeta && code == CfsMeta.STRUCTURE_END.code) {
            depth--
        }
        return NextResult(CfsResult.SUCCESS, entry)
    }

    private data class ScanResult(val result: CfsResult, val length: Int = 0)

    companion object {
        private fun scanNumber(buffer: ByteArray, offset: Int, available: Int): ScanResult {
            val unsigned = Uleb128.decode(buffer, offset, available)
            val signed = Sleb128.decode(buffer, offset, available)
            if (unsigned.isSuccess || signed.isSuccess) {
                return ScanResult(CfsResult.SUCCESS, if (unsigned.isSuccess) unsigned.length else signed.length)
            }
            if (unsigned.code == Uleb128.Status.TRUNCATED && signed.code == Sleb128.Status.TRUNCATED) {
                return ScanResult(CfsResult.TRUNCATED)
            }
            return ScanResult(CfsResult.VALUE_OUT_OF_RANGE)
        }

        fun readUnsigned(entry: CfsEntry): UnsignedResult {
            val data = entry.data
            if (entry.type != CfsEntryType.NUMERIC || data == null || entry.size == 0) {
                return UnsignedResult(CfsResult.INVALID_ARGUMENT)
            }
            val decoded = Uleb128.decode(data, entry.offset, entry.size)
            if (!decoded.isSuccess || decoded.length != entry.size) {
                return UnsignedResult(CfsResult.VALUE_OUT_OF_RANGE)
            }
            return UnsignedResult(CfsResult.SUCCESS, decoded.value)
        }

        fun readSigned(entry: CfsEntry): SignedResult {
            val data = entry.data
            if (entry.type != CfsEntryType.NUMERIC || data == null || entry.size == 0) {
                return SignedResult(CfsResult.INVALID_ARGUMENT)
            }
            val decoded = Sleb128.decode(data, entry.offset, entry.size)
            if (!decoded.isSuccess || decoded.length != entry.size) {
                return SignedResult(CfsResult.VALUE_OUT_OF_RANGE)
            }
            return SignedResult(CfsResult.SUCCESS, decoded.value)
        }

        @OptIn(ExperimentalUnsignedTypes::class)
        fun readUnsignedLayout(entry: CfsEntry, count: Int): UnsignedLayoutResult {
            val data = entry.data
            if (entry.type != CfsEntryType.LAYOUT || data == null ||
                count !in 2..4 || entry.parameter != count.toULong()
            ) {
                return UnsignedLayoutResult(CfsResult.INVALID_ARGUMENT)
            }
            val values = ULongArray(count)
            var consumed = 0
            for (i in 0 until count) {
                val decoded = Uleb128.decode(data, entry.offset + consumed, entry.size - consumed)
                if (!decoded.isSuccess) return UnsignedLayoutResult(CfsResult.VALUE_OUT_OF_RANGE)
                values[i] = decoded.value
                consumed += decoded.length
            }
            if (consumed != entry.size) return UnsignedLayoutResult(CfsResult.VALUE_OUT_OF_RANGE)
            return UnsignedLayoutResult(CfsResult.SUCCESS, values)
        }

        fun readSignedLayout(entry: CfsEntry, count: Int): SignedLayoutResult {
            val data = entry.data
            if (entry.type != CfsEntryType.LAYOUT || data == null ||
                count !in 2..4 || entry.parameter != count.toULong()
            ) {
                return SignedLayoutResult(CfsResult.INVALID_ARGUMENT)
            }
            val values = LongArray(count)
            var consumed = 0
            for (i in 0 until count) {
                val decoded = Sleb128.decode(data, entry.offset + consumed, entry.size - consumed)
                if (!decoded.isSuccess) return SignedLayoutResult(CfsResult.VALUE_OUT_OF_RANGE)
                values[i] = decoded.value
                consumed += decoded.length
            }
            if (consumed != entry.size) return SignedLayoutResult(CfsResult.VALUE_OUT_OF_RANGE)
            return SignedLayoutResult(CfsResult.SUCCESS, values)
        }

        fun readLogEntries(entry: CfsEntry): LogEntriesResult {
            val data = entry.data
            if (entry.type != CfsEntryType.BYTES ||
                entry.code != CfsNumeric.LOG_ENTRIES.code ||
                (data == null && entry.size != 0)
            ) {
                return LogEntriesResult(CfsResult.INVALID_ARGUMENT)
            }
            if (entry.size % LogEntry.SIZE != 0) {
                return LogEntriesResult(CfsResult.VALUE_OUT_OF_RANGE)
            }
            val count = entry.size / LogEntry.SIZE
            if (count == 0) {
                return LogEntriesResult(CfsResult.SUCCESS, emptyList())
            }
            val entries = ArrayList<LogEntry>(count)
            for (i in 0 until count) {
                entries.add(LogEntry.fromBinary(data!!, entry.offset + i * LogEntry.SIZE))
            }
            return LogEntriesResult(CfsResult.SUCCESS, entries)
        }
    }

    data class LogEntriesResult(
        val result: CfsResult,
        val entries: List<LogEntry> = emptyList(),
    ) {
        val isSuccess: Boolean get() = result == CfsResult.SUCCESS
    }
}
