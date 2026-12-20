package com.dogecoding.android_embedded.inertia.components.compact_field_stream

import com.dogecoding.android_embedded.micro_primitive.encoding.sleb.Sleb128
import com.dogecoding.android_embedded.micro_primitive.encoding.uleb.Uleb128
import java.util.Locale

/**
 * Immutable parsed tree representation of a CompactFieldStream document for Android/JVM inspection
 * and application-level decoding.
 *
 * Wire decoding delegates strictly to [CompactFieldStreamDecoder], preserving exact Inertia wire
 * semantics (including anonymous structures opened by [CfsMeta.STRUCTURE_SEPARATOR] and deferred
 * signed/unsigned interpretation of raw LEB128 payloads).
 */
data class CompactFieldStreamDocument(
    val version: ULong,
    val children: List<CfsNode>,
) {
    fun findStructures(concept: CfsConcept): List<CfsNode.Structure> =
        children.filterIsInstance<CfsNode.Structure>().filter { it.conceptId == concept.id }

    fun findFirstStructure(concept: CfsConcept): CfsNode.Structure? =
        findStructures(concept).firstOrNull()

    fun formatPretty(indentStep: String = "  "): String = buildString {
        append("CFS v").append(version)
        for (child in children) {
            append('\n')
            appendNode(child, level = 0, indentStep = indentStep)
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

            fun findFirstText(): Text? =
                children.filterIsInstance<Text>().firstOrNull()

            fun findFirstBytes(): Bytes? =
                children.filterIsInstance<Bytes>().firstOrNull()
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
        ) : CfsNode() {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is Bytes) return false
                return data.contentEquals(other.data)
            }

            override fun hashCode(): Int = data.contentHashCode()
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
                                    CfsResult.INVALID_STRUCTURE,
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
                                if (entry.code == CfsNumeric.UTF8.code) {
                                    currentChildren().add(CfsNode.Text(String(raw, Charsets.UTF_8), raw))
                                } else {
                                    currentChildren().add(CfsNode.Bytes(raw))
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

        private fun StringBuilder.appendNode(node: CfsNode, level: Int, indentStep: String) {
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
                            appendNode(child, level + 1, indentStep)
                        }
                        append('\n')
                        repeat(level) { append(indentStep) }
                        append('}')
                    }
                }

                is CfsNode.Numeric -> {
                    val vocab = node.vocabulary
                    val label = vocab?.displayName ?: "Field#${node.code}"
                    val valueText = formatNumericValue(node, vocab)
                    append(label).append(" = ").append(valueText)
                }

                is CfsNode.Layout -> {
                    val vocab = node.vocabulary
                    val label = vocab?.displayName ?: "Layout#${node.code}"
                    val componentsText = formatLayoutValues(node, vocab)
                    append(label).append(" = ").append(componentsText)
                }

                is CfsNode.Text -> {
                    append("Utf8 = \"").append(node.text).append('"')
                }

                is CfsNode.Bytes -> {
                    val hex = node.data.joinToString(" ") { b ->
                        String.format(Locale.US, "%02X", b.toInt() and 0xFF)
                    }
                    append("ByteArray[").append(node.data.size).append("] = ").append(hex)
                }
            }
        }

        private fun formatNumericValue(node: CfsNode.Numeric, vocab: CfsNumeric?): String {
            if (vocab?.prefersSignedDisplay == true) {
                node.asSigned()?.let { return it.toString() }
            }
            node.asUnsigned()?.let { return it.toString() }
            node.asSigned()?.let { return it.toString() }
            return node.rawBytes.joinToString(" ") { b ->
                String.format(Locale.US, "%02X", b.toInt() and 0xFF)
            }
        }

        @OptIn(ExperimentalUnsignedTypes::class)
        private fun formatLayoutValues(node: CfsNode.Layout, vocab: CfsNumeric?): String {
            if (vocab?.prefersSignedDisplay == true) {
                node.asSignedComponents()?.let { return it.joinToString(prefix = "[", postfix = "]") }
            }
            node.asUnsignedComponents()?.let { return it.joinToString(prefix = "[", postfix = "]") }
            node.asSignedComponents()?.let { return it.joinToString(prefix = "[", postfix = "]") }
            return "[]"
        }
    }
}
