package com.ditchoom.http.h3

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.DecodeException
import com.ditchoom.buffer.codec.DecodeKey
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Huffman
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.valueBytes
import com.ditchoom.sansio.Fields

/**
 * [DecodeContext] key supplying the [BufferPool] that Huffman (H=1) string decoding
 * borrows its transient scratch buffer from. When absent, decoding falls back to a
 * one-shot allocation. The stream layer sets this (e.g. its per-connection pool) so
 * header decoding does not allocate per field; the scratch buffer is released back
 * before [QpackFieldSectionCodec.decode] returns and never escapes.
 */
internal object QpackScratchPoolKey : DecodeKey<BufferPool>

/**
 * QPACK codec for an encoded field section (RFC 9204 §4.5), restricted to the
 * static table. The dynamic table is disabled, so the encoder always emits a
 * Required Insert Count of 0 and produces only static references and literals;
 * the decoder rejects anything that would require the dynamic table.
 *
 * Representations (RFC 9204 §4.5.2/§4.5.4/§4.5.6):
 * ```
 *   Indexed Field Line (static):           1 1 <index:6>
 *   Literal w/ Name Reference (static):    0 1 N 1 <nameIndex:4>  <value>
 *   Literal w/ Literal Name:               0 0 1 N H <nameLen:3>  <name> <value>
 * ```
 * Integers use [QpackPrefixedInteger]; the static table is [QpackStaticTable].
 *
 * String literals (names and values) are Huffman-coded (H=1) when that is strictly
 * shorter than the raw UTF-8 form, else written raw (H=0); both encodings are decoded
 * ([QpackHuffman]). Post-base and dynamic-table representations are rejected.
 * Names/values are treated as UTF-8.
 *
 * A field section is delimited by its enclosing HEADERS frame, not self-framing,
 * so [decode] consumes representations until the buffer is exhausted and
 * [frameSize] reports [FrameSize.Unframed].
 */
@InternalHttpApi
public object QpackFieldSectionCodec : Codec<List<QpackHeaderField>> {
    // First-byte flag bits (the low prefix bits stay 0 — see QpackPrefixedInteger).
    private const val INDEXED_STATIC = 0xC0 // 1 1 ......  (indexed, T=static)
    private const val LITERAL_NAME_REF_STATIC = 0x50 // 0 1 0 1 ....  (name-ref, N=0, T=static)
    private const val LITERAL_LITERAL_NAME = 0x20 // 0 0 1 0 0 ...  (literal name, N=0, H=0)
    private const val HUFFMAN_BIT = 0x80 // string literal H bit (7-bit length prefix)
    private const val NAME_HUFFMAN_BIT = 0x08 // literal-name H bit (3-bit length prefix)

    override fun encode(
        buffer: WriteBuffer,
        value: List<QpackHeaderField>,
        context: EncodeContext,
    ) {
        // Field section prefix: Required Insert Count = 0, Delta Base = 0 (S=0).
        QpackPrefixedInteger.encode(buffer, 0, prefixBits = 8)
        QpackPrefixedInteger.encode(buffer, 0, prefixBits = 7)
        for (field in value) encodeLine(buffer, field)
    }

    /**
     * [encode] of [head] (a section's pseudo-header fields, as text) followed by [fields], whose values are read as the bytes they
     * are: no String is made of one. [wireSizeOf] is its exact size.
     */
    internal fun encodeWith(
        buffer: WriteBuffer,
        head: List<QpackHeaderField>,
        fields: Fields,
    ) {
        QpackPrefixedInteger.encode(buffer, 0, prefixBits = 8)
        QpackPrefixedInteger.encode(buffer, 0, prefixBits = 7)
        for (i in head.indices) encodeLine(buffer, head[i])
        for (i in 0 until fields.size) {
            val name = fields.name(i).text
            fields.valueBytes(i) { octets, from, to -> encodeLine(buffer, name, octets, from, to) }
        }
    }

    private fun encodeLine(
        buffer: WriteBuffer,
        field: QpackHeaderField,
    ) {
        val exact = QpackStaticTable.indexOfText(field.name, field.value)
        if (exact >= 0) {
            QpackPrefixedInteger.encode(buffer, exact.toLong(), prefixBits = 6, firstByteFlags = INDEXED_STATIC)
            return
        }
        val nameIndex = QpackStaticTable.indexOfName(field.name)
        if (nameIndex >= 0) {
            QpackPrefixedInteger.encode(buffer, nameIndex.toLong(), prefixBits = 4, firstByteFlags = LITERAL_NAME_REF_STATIC)
        } else {
            writeLiteralName(buffer, field.name)
        }
        writeStringLiteral(buffer, field.value)
    }

    private fun encodeLine(
        buffer: WriteBuffer,
        name: String,
        value: ReadBuffer,
        from: Int,
        to: Int,
    ) {
        val exact = QpackStaticTable.indexOfBytes(name, value, from, to)
        if (exact >= 0) {
            QpackPrefixedInteger.encode(buffer, exact.toLong(), prefixBits = 6, firstByteFlags = INDEXED_STATIC)
            return
        }
        val nameIndex = QpackStaticTable.indexOfName(name)
        if (nameIndex >= 0) {
            QpackPrefixedInteger.encode(buffer, nameIndex.toLong(), prefixBits = 4, firstByteFlags = LITERAL_NAME_REF_STATIC)
        } else {
            writeLiteralName(buffer, name)
        }
        writeStringLiteral(buffer, value, from, to)
    }

    /** The octets of [value] at `[from, to)` as a string literal: Huffman-coded when strictly shorter, else as they are. */
    private fun writeStringLiteral(
        buffer: WriteBuffer,
        value: ReadBuffer,
        from: Int,
        to: Int,
    ) {
        val raw = to - from
        val huffman = Huffman.encodedLength(value, from, to)
        if (huffman < raw) {
            QpackPrefixedInteger.encode(buffer, huffman.toLong(), prefixBits = 7, firstByteFlags = HUFFMAN_BIT)
            Huffman.encode(value, from, to, buffer)
        } else {
            QpackPrefixedInteger.encode(buffer, raw.toLong(), prefixBits = 7)
            for (i in from until to) buffer.writeByte(value[i])
        }
    }

    /** The bytes [encodeWith] writes for [head] and [fields]. */
    internal fun wireSizeOf(
        head: List<QpackHeaderField>,
        fields: Fields,
    ): Int {
        var size = PREFIX_SIZE
        for (i in head.indices) size += fieldLineSize(head[i])
        for (i in 0 until fields.size) {
            val name = fields.name(i).text
            size += fields.valueBytes(i) { octets, from, to -> fieldLineSize(name, octets, from, to) }
        }
        return size
    }

    private fun fieldLineSize(
        name: String,
        value: ReadBuffer,
        from: Int,
        to: Int,
    ): Int {
        val exact = QpackStaticTable.indexOfBytes(name, value, from, to)
        if (exact >= 0) return QpackPrefixedInteger.encodedLength(exact.toLong(), prefixBits = 6)
        val valueBytes = minOf(to - from, Huffman.encodedLength(value, from, to))
        val literal = QpackPrefixedInteger.encodedLength(valueBytes.toLong(), prefixBits = 7) + valueBytes
        val nameIndex = QpackStaticTable.indexOfName(name)
        return if (nameIndex >= 0) {
            QpackPrefixedInteger.encodedLength(nameIndex.toLong(), prefixBits = 4) + literal
        } else {
            val nameBytes = encodedStringBytes(name)
            QpackPrefixedInteger.encodedLength(nameBytes.toLong(), prefixBits = 3) + nameBytes + literal
        }
    }

    /**
     * Writes a literal field name with a 3-bit length prefix, Huffman-coding it (H=1,
     * flag [NAME_HUFFMAN_BIT]) when that is strictly shorter than the raw UTF-8 form.
     */
    private fun writeLiteralName(
        buffer: WriteBuffer,
        name: String,
    ) {
        val raw = Utf8.Lenient.size(name)
        val huffman = QpackHuffman.huffmanByteLength(name)
        if (huffman < raw) {
            QpackPrefixedInteger.encode(
                buffer,
                huffman.toLong(),
                prefixBits = 3,
                firstByteFlags = LITERAL_LITERAL_NAME or NAME_HUFFMAN_BIT,
            )
            QpackHuffman.encode(buffer, name)
        } else {
            QpackPrefixedInteger.encode(buffer, raw.toLong(), prefixBits = 3, firstByteFlags = LITERAL_LITERAL_NAME)
            buffer.writeText(name, Utf8.Lenient)
        }
    }

    /**
     * Writes a string literal with a 7-bit length prefix, Huffman-coding it (H=1,
     * flag [HUFFMAN_BIT]) when that is strictly shorter than the raw UTF-8 form.
     */
    private fun writeStringLiteral(
        buffer: WriteBuffer,
        string: String,
    ) {
        val raw = Utf8.Lenient.size(string)
        val huffman = QpackHuffman.huffmanByteLength(string)
        if (huffman < raw) {
            QpackPrefixedInteger.encode(buffer, huffman.toLong(), prefixBits = 7, firstByteFlags = HUFFMAN_BIT)
            QpackHuffman.encode(buffer, string)
        } else {
            // H=0: the 7-bit length prefix occupies the first byte, high bit clear.
            QpackPrefixedInteger.encode(buffer, raw.toLong(), prefixBits = 7)
            buffer.writeText(string, Utf8.Lenient)
        }
    }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): List<QpackHeaderField> = decodeBounded(buffer, context, Long.MAX_VALUE)

    /**
     * [decode] of a section a peer sent, taking at most [limit] bytes of it (RFC 9114 §4.2.2): one over that, or malformed
     * (QPACK_DECOMPRESSION_FAILED, RFC 9204 §2.2), is the [Http3StreamException] [QpackDecoder] makes of it.
     */
    public fun decodeReceived(
        buffer: ReadBuffer,
        scratchPool: BufferPool,
        limit: ByteCount,
    ): List<QpackHeaderField> =
        try {
            decodeBounded(buffer, DecodeContext.Empty.with(QpackScratchPoolKey, scratchPool), limit.inWholeBytes)
        } catch (e: FieldSectionOverrun) {
            throw Http3StreamException(Http3Fault.FieldSectionTooLarge(limit))
        } catch (e: DecodeException) {
            throw Http3StreamException(Http3Violation.QpackDecompressionFailed(e))
        }

    /**
     * [decode], but a section that decodes to more than [limit] bytes (every field's name and value octets plus 32,
     * RFC 9114 §4.2.2) ends at the field that passes it with [FieldSectionOverrun], having made no string past it.
     */
    internal fun decodeBounded(
        buffer: ReadBuffer,
        context: DecodeContext,
        limit: Long,
    ): List<QpackHeaderField> {
        val requiredInsertCount = QpackPrefixedInteger.decode(buffer, prefixBits = 8)
        if (requiredInsertCount != 0L) {
            throw DecodeException(
                fieldPath = "QpackFieldSection.requiredInsertCount",
                bufferPosition = buffer.position(),
                expected = "0 (dynamic table disabled)",
                actual = requiredInsertCount.toString(),
            )
        }
        // Delta Base (S bit + 7-bit prefix) — read to advance; unused with RIC=0.
        val deltaBaseFirst = buffer.readByte().toInt() and 0xFF
        QpackPrefixedInteger.decodeFromFirstByte(buffer, deltaBaseFirst, prefixBits = 7)

        val fields = mutableListOf<QpackHeaderField>()
        val scratchPool: BufferPool? = context.get(QpackScratchPoolKey)
        var left = limit
        while (buffer.hasRemaining()) {
            val field = decodeFieldLine(buffer, scratchPool, left)
            left -= qpackEntrySize(field.name, field.value)
            if (left < 0) throw FieldSectionOverrun()
            fields.add(field)
        }
        return fields
    }

    private fun decodeFieldLine(
        buffer: ReadBuffer,
        scratchPool: BufferPool?,
        left: Long,
    ): QpackHeaderField {
        val first = buffer.readByte().toInt() and 0xFF
        return when {
            first and 0x80 != 0 -> {
                // Indexed Field Line: 1 T <index:6>; T (bit 6) = 1 → static table.
                requireStatic(buffer, first and 0x40 != 0, "indexed field line")
                val index = QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 6).toInt()
                staticEntry(buffer, index)
            }
            first and 0x40 != 0 -> {
                // Literal w/ Name Reference: 0 1 N T <nameIndex:4>; T (bit 4) = 1 → static.
                requireStatic(buffer, first and 0x10 != 0, "literal field line with name reference")
                val nameIndex = QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 4).toInt()
                QpackHeaderField(staticEntry(buffer, nameIndex).name, readStringLiteral(buffer, scratchPool, left))
            }
            first and 0x20 != 0 -> {
                // Literal w/ Literal Name: 0 0 1 N H <nameLen:3> <name> <value>.
                val huffman = first and 0x08 != 0
                val nameLength = QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 3).toInt()
                if (nameLength > left) throw FieldSectionOverrun()
                val name = readString(buffer, nameLength, huffman, "name", scratchPool)
                QpackHeaderField(name, readStringLiteral(buffer, scratchPool, left))
            }
            else ->
                throw DecodeException(
                    fieldPath = "QpackFieldSection",
                    bufferPosition = buffer.position(),
                    expected = "a static indexed or literal representation",
                    actual = "post-base or dynamic-table representation (first byte 0x${first.toByte().toHexPad()})",
                )
        }
    }

    private fun readStringLiteral(
        buffer: ReadBuffer,
        scratchPool: BufferPool?,
        left: Long,
    ): String {
        val first = buffer.readByte().toInt() and 0xFF
        val huffman = first and HUFFMAN_BIT != 0
        val length = QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 7).toInt()
        if (length > left) throw FieldSectionOverrun()
        return readString(buffer, length, huffman, "value", scratchPool)
    }

    private fun readString(
        buffer: ReadBuffer,
        length: Int,
        huffman: Boolean,
        what: String,
        scratchPool: BufferPool?,
    ): String {
        // A hostile/truncated representation can declare a length past the buffer;
        // reject it cleanly rather than over-reading (applies to both encodings —
        // [length] counts the encoded bytes, Huffman or raw).
        if (length > buffer.remaining()) {
            throw DecodeException(
                fieldPath = "QpackFieldSection.$what",
                bufferPosition = buffer.position(),
                expected = "$length string byte(s) within the field section",
                actual = "${buffer.remaining()} byte(s) remaining",
            )
        }
        return if (huffman) {
            QpackHuffman.decode(buffer, length, "QpackFieldSection.$what", scratchPool)
        } else {
            buffer.readQpackText(length, "QpackFieldSection.$what")
        }
    }

    /** Static-table lookup that surfaces an out-of-range index as a [DecodeException]. */
    private fun staticEntry(
        buffer: ReadBuffer,
        index: Int,
    ): QpackHeaderField {
        if (index !in 0 until QpackStaticTable.size) {
            throw DecodeException(
                fieldPath = "QpackFieldSection",
                bufferPosition = buffer.position(),
                expected = "a static table index in 0..${QpackStaticTable.size - 1}",
                actual = index.toString(),
            )
        }
        return QpackStaticTable.entry(index)
    }

    private fun requireStatic(
        buffer: ReadBuffer,
        isStatic: Boolean,
        representation: String,
    ) {
        if (!isStatic) {
            throw DecodeException(
                fieldPath = "QpackFieldSection",
                bufferPosition = buffer.position(),
                expected = "a static-table reference",
                actual = "dynamic-table $representation — dynamic table is disabled",
            )
        }
    }

    override val wireSize: WireSize = WireSize.atLeast(PREFIX_SIZE.bytes)

    override fun wireSize(
        value: List<QpackHeaderField>,
        context: EncodeContext,
    ): WireSize = WireSize.exact((PREFIX_SIZE + value.sumOf { fieldLineSize(it) }).bytes)

    private fun fieldLineSize(field: QpackHeaderField): Int {
        val exact = QpackStaticTable.indexOfText(field.name, field.value)
        if (exact >= 0) return QpackPrefixedInteger.encodedLength(exact.toLong(), prefixBits = 6)
        val nameIndex = QpackStaticTable.indexOfName(field.name)
        return if (nameIndex >= 0) {
            QpackPrefixedInteger.encodedLength(nameIndex.toLong(), prefixBits = 4) + stringLiteralSize(field.value)
        } else {
            val nameBytes = encodedStringBytes(field.name)
            QpackPrefixedInteger.encodedLength(nameBytes.toLong(), prefixBits = 3) + nameBytes + stringLiteralSize(field.value)
        }
    }

    private fun stringLiteralSize(string: String): Int {
        val bytes = encodedStringBytes(string)
        return QpackPrefixedInteger.encodedLength(bytes.toLong(), prefixBits = 7) + bytes
    }

    /**
     * Bytes the chosen string encoding occupies — Huffman when strictly shorter, else
     * raw UTF-8. Mirrors the choice in [writeStringLiteral]/[writeLiteralName] so
     * [wireSize] stays exactly equal to the encoded length.
     */
    private fun encodedStringBytes(string: String): Int {
        val raw = Utf8.Lenient.size(string)
        return minOf(raw, QpackHuffman.huffmanByteLength(string))
    }

    private const val PREFIX_SIZE = 2 // RIC (0x00) + Delta Base (0x00)

    private fun Byte.toHexPad(): String = (toInt() and 0xFF).toString(16).padStart(2, '0')
}
