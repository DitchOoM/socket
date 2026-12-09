package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.DecodeException
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.utf8Size
import com.ditchoom.http.InternalHttpApi

/**
 * A QPACK string literal (RFC 9204 §4.5.1's "String Literal", reused for names and values across the
 * field-section and encoder-stream representations). The first byte holds the representation's flag
 * bits, an `H` bit at position [prefixBits] (`1 shl prefixBits`), and a [prefixBits]-wide integer
 * length; the bytes follow, Huffman-coded ([QpackHuffman]) when `H=1` else raw UTF-8.
 *
 * Encoding chooses Huffman only when it is strictly shorter, matching the length [size] reports so
 * `wireSize` callers stay exact. The differing prefix widths (7 for values, 3/5 for names) are all
 * expressed by [prefixBits]; [flags] carries any representation pattern bits *above* the `H` bit.
 *
 * Raw literals transcode under [Utf8.Lenient] in **both** directions. That is the policy whose
 * `size` is `utf8Size()`, so the length prefix written here cannot disagree with the bytes that
 * follow it — the two are the same function by construction, on every platform.
 */
@InternalHttpApi
public object QpackStringLiteral {
    public fun write(
        buffer: WriteBuffer,
        string: String,
        prefixBits: Int,
        flags: Int = 0,
    ) {
        val raw = string.utf8Size()
        val huffman = QpackHuffman.huffmanByteLength(string)
        val huffmanBit = 1 shl prefixBits
        if (huffman < raw) {
            QpackPrefixedInteger.encode(buffer, huffman.toLong(), prefixBits, firstByteFlags = flags or huffmanBit)
            QpackHuffman.encode(buffer, string)
        } else {
            QpackPrefixedInteger.encode(buffer, raw.toLong(), prefixBits, firstByteFlags = flags)
            buffer.writeText(string, Utf8.Lenient)
        }
    }

    /** Bytes [write] occupies for [string] at [prefixBits] (Huffman when strictly shorter, else raw). */
    public fun size(
        string: String,
        prefixBits: Int,
    ): Int {
        val bytes = minOf(string.utf8Size(), QpackHuffman.huffmanByteLength(string))
        return QpackPrefixedInteger.encodedLength(bytes.toLong(), prefixBits) + bytes
    }

    /**
     * Total bytes the string literal at [offset] declares (its length prefix + content), or null until its length
     * prefix is buffered. For peeking instruction lengths off an unframed stream.
     */
    public fun peekLength(
        stream: StreamProcessor,
        offset: Int,
        prefixBits: Int,
    ): Long? {
        val lengthPrefix = QpackPrefixedInteger.peek(stream, offset, prefixBits) ?: return null
        return lengthPrefix.byteLength + lengthPrefix.value
    }

    /** Read a string literal whose first byte hasn't been consumed yet. */
    public fun read(
        buffer: ReadBuffer,
        prefixBits: Int,
        fieldName: String,
        scratchPool: BufferPool?,
        maxLength: Long = Long.MAX_VALUE,
    ): String = readFromFirstByte(buffer, buffer.readByte().toInt() and 0xFF, prefixBits, fieldName, scratchPool, maxLength)

    /** Read a string literal given its already-read [firstByte] (the caller inspected its flag bits). */
    public fun readFromFirstByte(
        buffer: ReadBuffer,
        firstByte: Int,
        prefixBits: Int,
        fieldName: String,
        scratchPool: BufferPool?,
        maxLength: Long = Long.MAX_VALUE,
    ): String {
        val huffman = firstByte and (1 shl prefixBits) != 0
        val length = QpackPrefixedInteger.decodeFromFirstByte(buffer, firstByte, prefixBits)
        // A literal longer than what the section may still hold is refused before a string is made of it, so a section
        // cannot be made to allocate far past its limit (RFC 9114 §4.2.2).
        if (length > maxLength) throw FieldSectionOverrun()
        // A truncated/hostile literal can declare a length past the buffer; reject rather than over-read.
        if (length > buffer.remaining()) {
            throw DecodeException(
                fieldPath = fieldName,
                bufferPosition = buffer.position(),
                expected = "$length string byte(s) available",
                actual = "${buffer.remaining()} byte(s) remaining",
            )
        }
        return if (huffman) {
            QpackHuffman.decode(buffer, length.toInt(), fieldName, scratchPool)
        } else {
            buffer.readQpackText(length.toInt(), fieldName)
        }
    }
}
