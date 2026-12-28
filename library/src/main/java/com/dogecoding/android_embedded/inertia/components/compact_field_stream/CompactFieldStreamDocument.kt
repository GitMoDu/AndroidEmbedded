package com.dogecoding.android_embedded.inertia.components.compact_field_stream

import com.dogecoding.android_embedded.inertia.components.log.model.LogEntry
import com.dogecoding.android_embedded.micro_primitive.encoding.sleb.Sleb128
import com.dogecoding.android_embedded.micro_primitive.encoding.uleb.Uleb128
import java.util.Locale

/**
 * Immutable parsed tree representation of a CompactFieldStream document for Android/JVM inspection
 * and application-level decoding.
 *
 * Wire decoding delegates strictly to [CompactFieldStreamDecoder], preserving exact Inertia wire
 * semantics (including anonymous structures opened by [CfsMeta.STRUCTURE_SEPARATOR], banded
 * unknown-entry framing, and deferred signed/unsigned interpretation of raw LEB128 payloads).
 */
data class CompactFieldStreamDocument(
    val version: ULong,
    val children: List<CfsNode>,
) {
    fun findStructures(concept: CfsConcept): List<CfsNode.Structure> =
        children.filterIsInstance<CfsNode.Structure>().filter { it.conceptId == concept.id }

    fun findFirstStructure(concept: CfsConcept): CfsNode.Structure? =
        findStructures(concept).firstOrNull()

    fun collectLogEntries(): List<LogEntry> {
        val result = mutableListOf<LogEntry>()
        collectLogEntriesFrom(children, result)
        return result
    }

    fun hasLogEntries(): Boolean = hasLogEntriesIn(children)

    fun formatPretty(
        indentStep: String = "  ",
        logEntryFormatter: ((LogEntry) -> String)? = null,
    ): String = buildString {
        append("CFS v").append(version)
        for (child in children) {
            append('\n')
            appendNode(child, level = 0, indentStep = indentStep, logEntryFormatter = logEntryFormatter)
        }
    }

    sealed class CfsNode {
        data class Structure(
            val conceptId: ULong?,
            val children: List<CfsNode>,
        ) : CfsNode() {
            val concept: CfsConcept?
                get() = conceptId?.let { CfsConcept.fromId(it) }

            fun findStructures(concept: CfsConcept): List<Structure> =
                children.filterIsInstance<Structure>().filter { it.conceptId == concept.id }

            fun findFirstStructure(concept: CfsConcept): Structure? =
                findStructures(concept).firstOrNull()

            fun findFirstNumeric(code: CfsNumeric): Numeric? =
                children.filterIsInstance<Numeric>().firstOrNull { it.code == code.code }

            fun findFirstLayout(code: CfsNumeric): Layout? =
                children.filterIsInstance<Layout>().firstOrNull { it.code == code.code }

            fun findFirstText(): Text? =
                children.filterIsInstance<Text>().firstOrNull()

            fun findFirstBytes(): Bytes? =
                children.filterIsInstance<Bytes>().firstOrNull()

            fun findFirstLogEntries(): LogEntries? =
                children.filterIsInstance<LogEntries>().firstOrNull()

            fun findAllLogEntries(): List<LogEntries> =
                children.filterIsInstance<LogEntries>()
        }

        data class Numeric(
            val code: Int,
            val rawBytes: ByteArray,
        ) : CfsNode() {
            val vocabulary: CfsNumeric?
                get() = CfsNumeric.fromCode(code)

            fun asUnsigned(): ULong? {
                val decoded = Uleb128.decode(rawBytes)
                return if (decoded.isSuccess && decoded.length == rawBytes.size) decoded.value else null
            }

            fun asSigned(): Long? {
                val decoded = Sleb128.decode(rawBytes)
                return if (decoded.isSuccess && decoded.length == rawBytes.size) decoded.value else null
            }

            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is Numeric) return false
                return code == other.code && rawBytes.contentEquals(other.rawBytes)
            }

            override fun hashCode(): Int = 31 * code + rawBytes.contentHashCode()
        }

        data class Layout(
            val code: Int,
            val componentCount: Int,
            val rawBytes: ByteArray,
        ) : CfsNode() {
            val vocabulary: CfsNumeric?
                get() = CfsNumeric.fromCode(code)

            @OptIn(ExperimentalUnsignedTypes::class)
            fun asUnsignedComponents(): ULongArray? {
                val entry = CfsEntry(
                    type = CfsEntryType.LAYOUT,
                    code = code,
                    parameter = componentCount.toULong(),
                    data = rawBytes,
                    offset = 0,
                    size = rawBytes.size,
                )
                val res = CompactFieldStreamDecoder.readUnsignedLayout(entry, componentCount)
                return if (res.isSuccess) res.values else null
            }

            fun asSignedComponents(): LongArray? {
                val entry = CfsEntry(
                    type = CfsEntryType.LAYOUT,
                    code = code,
                    parameter = componentCount.toULong(),
                    data = rawBytes,
                    offset = 0,
                    size = rawBytes.size,
                )
                val res = CompactFieldStreamDecoder.readSignedLayout(entry, componentCount)
                return if (res.isSuccess) res.values else null
            }

            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is Layout) return false
                return code == other.code &&
                    componentCount == other.componentCount &&
                    rawBytes.contentEquals(other.rawBytes)
            }

            override fun hashCode(): Int =
                31 * (31 * code + componentCount) + rawBytes.contentHashCode()
        }

        data class Text(
            val text: String,
            val rawBytes: ByteArray,
        ) : CfsNode() {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is Text) return false
                return text == other.text && rawBytes.contentEquals(other.rawBytes)
            }

            override fun hashCode(): Int = 31 * text.hashCode() + rawBytes.contentHashCode()
        }

        data class Bytes(
            val data: ByteArray,
            val code: Int = CfsNumeric.BYTE_ARRAY.code,
        ) : CfsNode() {
            val vocabulary: CfsNumeric?
                get() = CfsNumeric.fromCode(code)

            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is Bytes) return false
                return code == other.code && data.contentEquals(other.data)
            }

            override fun hashCode(): Int = 31 * code + data.contentHashCode()
        }

        data class LogEntries(
            val entries: List<LogEntry>,
            val rawBytes: ByteArray,
        ) : CfsNode() {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is LogEntries) return false
                return entries == other.entries && rawBytes.contentEquals(other.rawBytes)
            }

            override fun hashCode(): Int = 31 * entries.hashCode() + rawBytes.contentHashCode()
        }
    }

    sealed class ParseResult {
        data class Valid(val document: CompactFieldStreamDocument) : ParseResult()
        data class Invalid(val result: CfsResult, val reason: String) : ParseResult()
    }

    companion object {
        private class OpenStructure(
            val conceptId: ULong?,
            val children: MutableList<CfsNode> = mutableListOf(),
        )

        fun parse(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): ParseResult {
            val decoder = CompactFieldStreamDecoder(bytes, offset, length)
            val versionResult = decoder.readVersion()
            if (!versionResult.isSuccess) {
                return ParseResult.Invalid(
                    result = versionResult.result,
                    reason = "Failed to read CFS version: ${versionResult.result}",
                )
            }

            val rootChildren = mutableListOf<CfsNode>()
            val stack = ArrayDeque<OpenStructure>()

            fun currentChildren(): MutableList<CfsNode> =
                stack.lastOrNull()?.children ?: rootChildren

            while (true) {
                val next = decoder.next()
                when (next.result) {
                    CfsResult.END -> {
                        return ParseResult.Valid(
                            CompactFieldStreamDocument(
                                version = versionResult.version,
                                children = rootChildren.toList(),
                            ),
                        )
                    }

                    CfsResult.SUCCESS -> {
                        val entry = next.entry ?: return ParseResult.Invalid(
                            CfsResult.INVALID_STATE,
                            "Decoder returned SUCCESS with null entry",
                        )
                        when (entry.type) {
                            CfsEntryType.META -> when (CfsMeta.fromCode(entry.code)) {
                                CfsMeta.STRUCTURE_BEGIN -> {
                                    stack.addLast(OpenStructure(conceptId = null))
                                }

                                CfsMeta.STRUCTURE_BEGIN_ID -> {
                                    stack.addLast(OpenStructure(conceptId = entry.parameter))
                                }

                                CfsMeta.STRUCTURE_END -> {
                                    val closed = stack.removeLast()
                                    currentChildren().add(
                                        CfsNode.Structure(
                                            conceptId = closed.conceptId,
                                            children = closed.children.toList(),
                                        ),
                                    )
                                }

                                CfsMeta.STRUCTURE_SEPARATOR -> {
                                    val closed = stack.removeLast()
                                    currentChildren().add(
                                        CfsNode.Structure(
                                            conceptId = closed.conceptId,
                                            children = closed.children.toList(),
                                        ),
                                    )
                                    stack.addLast(OpenStructure(conceptId = null))
                                }

                                null -> return ParseResult.Invalid(
                                    CfsResult.INVALID_ARGUMENT,
                                    "Unknown meta code: ${entry.code}",
                                )
                            }

                            CfsEntryType.NUMERIC -> {
                                currentChildren().add(
                                    CfsNode.Numeric(
                                        code = entry.code,
                                        rawBytes = entry.copyBytes(),
                                    ),
                                )
                            }

                            CfsEntryType.LAYOUT -> {
                                currentChildren().add(
                                    CfsNode.Layout(
                                        code = entry.code,
                                        componentCount = entry.parameter.toInt(),
                                        rawBytes = entry.copyBytes(),
                                    ),
                                )
                            }

                            CfsEntryType.BYTES -> {
                                val raw = entry.copyBytes()
                                when {
                                    entry.code == CfsNumeric.UTF8.code -> {
                                        currentChildren().add(CfsNode.Text(String(raw, Charsets.UTF_8), raw))
                                    }

                                    entry.code == CfsNumeric.LOG_ENTRIES.code &&
                                        raw.size % LogEntry.SIZE == 0 -> {
                                        val count = raw.size / LogEntry.SIZE
                                        val entries = ArrayList<LogEntry>(count)
                                        for (i in 0 until count) {
                                            entries.add(LogEntry.fromBinary(raw, i * LogEntry.SIZE))
                                        }
                                        currentChildren().add(CfsNode.LogEntries(entries, raw))
                                    }

                                    else -> {
                                        currentChildren().add(CfsNode.Bytes(raw, code = entry.code))
                                    }
                                }
                            }

                            CfsEntryType.INVALID -> return ParseResult.Invalid(
                                CfsResult.INVALID_STATE,
                                "Invalid entry type",
                            )
                        }
                    }

                    else -> return ParseResult.Invalid(
                        result = next.result,
                        reason = "CFS decode error: ${next.result}",
                    )
                }
            }
        }

        private fun collectLogEntriesFrom(nodes: List<CfsNode>, out: MutableList<LogEntry>) {
            for (node in nodes) {
                when (node) {
                    is CfsNode.LogEntries -> out.addAll(node.entries)
                    is CfsNode.Structure -> collectLogEntriesFrom(node.children, out)
                    else -> Unit
                }
            }
        }

        private fun hasLogEntriesIn(nodes: List<CfsNode>): Boolean {
            for (node in nodes) {
                when (node) {
                    is CfsNode.LogEntries -> return true
                    is CfsNode.Structure -> if (hasLogEntriesIn(node.children)) return true
                    else -> Unit
                }
            }
            return false
        }

        private fun formatLogEntryPlain(entry: LogEntry): String =
            String.format(
                Locale.US,
                "[%s] tag=%d inst=%d code=%d val=%d",
                entry.type.name.uppercase(Locale.US),
                entry.tag.toLong(),
                entry.instance.toInt(),
                entry.code.toInt(),
                entry.value.toInt(),
            )

        private fun StringBuilder.appendNode(
            node: CfsNode,
            level: Int,
            indentStep: String,
            logEntryFormatter: ((LogEntry) -> String)?,
        ) {
            repeat(level) { append(indentStep) }
            when (node) {
                is CfsNode.Structure -> {
                    val label = when {
                        node.concept != null -> node.concept!!.displayName
                        node.conceptId != null -> "Concept#${node.conceptId}"
                        else -> null
                    }
                    if (label != null) {
                        append(label).append(" {")
                    } else {
                        append('{')
                    }
                    if (node.children.isEmpty()) {
                        append('}')
                    } else {
                        for (child in node.children) {
                            append('\n')
                            appendNode(child, level + 1, indentStep, logEntryFormatter)
                        }
                        append('\n')
                        repeat(level) { append(indentStep) }
                        append('}')
                    }
                }

                is CfsNode.Numeric -> {
                    val vocab = node.vocabulary
                    val label = vocab?.displayName ?: "Field#${node.code}"
                    append(label).append(" = ").append(formatNumericValue(node, vocab))
                }

                is CfsNode.Layout -> {
                    val vocab = node.vocabulary
                    val label = vocab?.displayName ?: "Layout#${node.code}"
                    append(label).append(" = ").append(formatLayoutValues(node, vocab))
                }

                is CfsNode.Text -> {
                    append("Utf8 = \"").append(node.text).append('"')
                }

                is CfsNode.Bytes -> {
                    val label = node.vocabulary?.displayName ?: "Bytes#${node.code}"
                    val hex = node.data.joinToString(" ") { b ->
                        String.format(Locale.US, "%02X", b.toInt() and 0xFF)
                    }
                    append(label).append('[').append(node.data.size).append("] = ").append(hex)
                }

                is CfsNode.LogEntries -> {
                    append("LogEntries[").append(node.entries.size).append(']')
                    if (node.entries.isEmpty()) {
                        append(" = []")
                    } else {
                        append(" {")
                        for (logEntry in node.entries) {
                            append('\n')
                            repeat(level + 1) { append(indentStep) }
                            val formatted = logEntryFormatter?.invoke(logEntry) ?: formatLogEntryPlain(logEntry)
                            append(formatted)
                        }
                        append('\n')
                        repeat(level) { append(indentStep) }
                        append('}')
                    }
                }
            }
        }

        private fun formatNumericValue(node: CfsNode.Numeric, vocab: CfsNumeric?): String {
            if (vocab != null) {
                when (vocab) {
                    CfsNumeric.BOOL -> {
                        node.asUnsigned()?.let { v ->
                            return when (v) {
                                0uL -> "false"
                                1uL -> "true"
                                else -> v.toString()
                            }
                        }
                    }

                    CfsNumeric.FLAGS -> {
                        node.asUnsigned()?.let { v ->
                            return "0x" + v.toString(16).uppercase(Locale.US)
                        }
                    }

                    CfsNumeric.TEMPERATURE_CENTI_KELVIN -> {
                        node.asUnsigned()?.let { raw ->
                            val kelvinText = formatUnsignedFixedDecimal(raw, decimalPlaces = 2)
                            if (raw <= Long.MAX_VALUE.toULong()) {
                                val celsiusText = formatSignedFixedDecimal(
                                    raw.toLong() - ABSOLUTE_ZERO_CENTI_KELVIN,
                                    decimalPlaces = 2,
                                )
                                return "$kelvinText K ($celsiusText °C)"
                            }
                            return "$kelvinText K"
                        }
                    }

                    CfsNumeric.FRACTION_UNSIGNED_8,
                    CfsNumeric.FRACTION_UNSIGNED_16,
                    CfsNumeric.FRACTION_UNSIGNED_32 -> {
                        node.asUnsigned()?.let { raw ->
                            val pct = formatUnsignedPercentTenths(raw, vocab.fractionDenominator)
                            return if (pct != null) "$pct ($raw)" else raw.toString()
                        }
                    }

                    CfsNumeric.FRACTION_SIGNED_8,
                    CfsNumeric.FRACTION_SIGNED_16,
                    CfsNumeric.FRACTION_SIGNED_32 -> {
                        node.asSigned()?.let { raw ->
                            val pct = formatSignedPercentTenths(raw, vocab.fractionDenominator)
                            return if (pct != null) "$pct ($raw)" else raw.toString()
                        }
                    }

                    else -> {
                        val unit = vocab.unitSymbol
                        if (vocab.decimalPlaces > 0) {
                            val formatted = if (vocab.isSigned) {
                                node.asSigned()?.let { formatSignedFixedDecimal(it, vocab.decimalPlaces) }
                            } else {
                                node.asUnsigned()?.let { formatUnsignedFixedDecimal(it, vocab.decimalPlaces) }
                            }
                            if (formatted != null) {
                                return when {
                                    unit == null -> formatted
                                    unit == "°" -> "$formatted$unit"
                                    else -> "$formatted $unit"
                                }
                            }
                        } else if (vocab.isSigned) {
                            node.asSigned()?.let { v ->
                                return if (unit != null) "$v $unit" else v.toString()
                            }
                        } else {
                            node.asUnsigned()?.let { v ->
                                return if (unit != null) "$v $unit" else v.toString()
                            }
                        }
                    }
                }
            }

            node.asUnsigned()?.let { return it.toString() }
            node.asSigned()?.let { return it.toString() }
            return node.rawBytes.joinToString(" ") { b ->
                String.format(Locale.US, "%02X", b.toInt() and 0xFF)
            }
        }

        @OptIn(ExperimentalUnsignedTypes::class)
        private fun formatLayoutValues(node: CfsNode.Layout, vocab: CfsNumeric?): String {
            when (vocab) {
                CfsNumeric.DATE_YMD -> {
                    node.asUnsignedComponents()?.let { c ->
                        if (c.size == 3) {
                            val y = c[0].toString().padStart(4, '0')
                            val m = c[1].toString().padStart(2, '0')
                            val d = c[2].toString().padStart(2, '0')
                            return "$y-$m-$d"
                        }
                    }
                }

                CfsNumeric.DATE_TIME_YMD_SECONDS -> {
                    node.asUnsignedComponents()?.let { c ->
                        if (c.size == 4) {
                            val y = c[0].toString().padStart(4, '0')
                            val m = c[1].toString().padStart(2, '0')
                            val d = c[2].toString().padStart(2, '0')
                            val secOfDay = c[3]
                            if (secOfDay < 86400uL) {
                                val hh = (secOfDay / 3600uL).toString().padStart(2, '0')
                                val mm = ((secOfDay % 3600uL) / 60uL).toString().padStart(2, '0')
                                val ss = (secOfDay % 60uL).toString().padStart(2, '0')
                                return "$y-$m-$d $hh:$mm:$ss"
                            }
                            return "$y-$m-$d +${secOfDay}s"
                        }
                    }
                }

                CfsNumeric.RGB_888 -> {
                    node.asUnsignedComponents()?.let { c ->
                        if (c.size == 3) {
                            return "rgb(${c[0]}, ${c[1]}, ${c[2]})"
                        }
                    }
                }

                CfsNumeric.RGBA_8888 -> {
                    node.asUnsignedComponents()?.let { c ->
                        if (c.size == 4) {
                            return "rgba(${c[0]}, ${c[1]}, ${c[2]}, ${c[3]})"
                        }
                    }
                }

                CfsNumeric.GEO_LAT_LON_E7 -> {
                    node.asSignedComponents()?.let { c ->
                        if (c.size == 2) {
                            val lat = formatSignedFixedDecimal(c[0], decimalPlaces = 7)
                            val lon = formatSignedFixedDecimal(c[1], decimalPlaces = 7)
                            return "[$lat°, $lon°]"
                        }
                    }
                }

                CfsNumeric.EULER_CENTI_DEG_RPY -> {
                    node.asSignedComponents()?.let { c ->
                        if (c.size == 3) {
                            val r = formatSignedFixedDecimal(c[0], decimalPlaces = 2)
                            val p = formatSignedFixedDecimal(c[1], decimalPlaces = 2)
                            val y = formatSignedFixedDecimal(c[2], decimalPlaces = 2)
                            return "[$r°, $p°, $y°]"
                        }
                    }
                }

                CfsNumeric.QUATERNION_Q15_XYZW -> {
                    node.asSignedComponents()?.let { c ->
                        if (c.size == 4) {
                            val parts = c.map { formatQ15FourDecimals(it) }
                            return parts.joinToString(prefix = "[", postfix = "]")
                        }
                    }
                }

                else -> Unit
            }

            val suffix = vocab?.unitSymbol?.let { " $it" } ?: ""
            if (vocab?.isSigned == true) {
                node.asSignedComponents()?.let {
                    return it.joinToString(prefix = "[", postfix = "]$suffix")
                }
            }
            node.asUnsignedComponents()?.let {
                return it.joinToString(prefix = "[", postfix = "]$suffix")
            }
            node.asSignedComponents()?.let {
                return it.joinToString(prefix = "[", postfix = "]$suffix")
            }
            return "[]"
        }

        private const val ABSOLUTE_ZERO_CENTI_KELVIN: Long = 27315L

        private fun pow10ULong(exponent: Int): ULong {
            var result = 1uL
            repeat(exponent) { result *= 10uL }
            return result
        }

        private fun formatUnsignedFixedDecimal(value: ULong, decimalPlaces: Int): String {
            if (decimalPlaces <= 0) return value.toString()
            val divisor = pow10ULong(decimalPlaces)
            val whole = value / divisor
            val frac = (value % divisor).toString().padStart(decimalPlaces, '0')
            return "$whole.$frac"
        }

        private fun formatSignedFixedDecimal(value: Long, decimalPlaces: Int): String {
            val negative = value < 0L
            val magnitude = if (negative) 0uL - value.toULong() else value.toULong()
            val formatted = formatUnsignedFixedDecimal(magnitude, decimalPlaces)
            return if (negative) "-$formatted" else formatted
        }

        private fun formatUnsignedPercentTenths(numerator: ULong, denominator: ULong): String? {
            if (denominator == 0uL) return null
            val wholeQuotient = numerator / denominator
            if (wholeQuotient > ULong.MAX_VALUE / 1000uL - 1uL) return null
            val remainder = numerator % denominator
            val scaledTenths = wholeQuotient * 1000uL +
                (remainder * 1000uL + denominator / 2uL) / denominator
            return formatUnsignedFixedDecimal(scaledTenths, decimalPlaces = 1) + "%"
        }

        private fun formatSignedPercentTenths(numerator: Long, denominator: ULong): String? {
            if (denominator == 0uL) return null
            val negative = numerator < 0L
            val magnitude = if (negative) 0uL - numerator.toULong() else numerator.toULong()
            val formatted = formatUnsignedPercentTenths(magnitude, denominator) ?: return null
            return if (negative && formatted != "0.0%") "-$formatted" else formatted
        }

        private fun formatQ15FourDecimals(raw: Long): String {
            val negative = raw < 0L
            val magnitude = if (negative) 0uL - raw.toULong() else raw.toULong()
            val denom = 32768uL
            val wholeQuotient = magnitude / denom
            if (wholeQuotient > ULong.MAX_VALUE / 10000uL - 1uL) return raw.toString()
            val remainder = magnitude % denom
            val scaled = wholeQuotient * 10000uL + (remainder * 10000uL + denom / 2uL) / denom
            val formatted = formatUnsignedFixedDecimal(scaled, decimalPlaces = 4)
            return if (negative && formatted != "0.0000") "-$formatted" else formatted
        }
    }
}
