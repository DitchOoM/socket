package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeException
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.http.Huffman

/**
 * HTTP's Huffman code ([Huffman], which HPACK and QPACK share: RFC 9204 §4.1.2) on QPACK's strings: UTF-8 text, and a
 * [DecodeException] for a string that is not one.
 */
internal object QpackHuffman {
    /** U+FFFD REPLACEMENT CHARACTER — what an unpaired surrogate encodes as (see [forEachUtf8Octet]). */
    private const val REPLACEMENT_CHAR = 0xFFFD

    /** Shortest code length, used to bound the decoded-octet count for allocation. */
    private const val MIN_CODE_BITS = 5

    /**
     * Decodes the [byteLength] Huffman-coded bytes [buffer] is at, which it holds, into the text they represent.
     *
     * @param fieldPath path reported on a [DecodeException]; the caller supplies its
     * own context (e.g. `"QpackFieldSection.value"`).
     * @param scratchPool optional pool the transient decode buffer is acquired from
     * and released back to; when null a one-shot buffer is allocated instead. The
     * scratch buffer never escapes (its octets are copied into the returned String),
     * so it is always released before returning (back to the pool, or freed when there is none) — including on a decode error.
     */
    fun decode(
        buffer: ReadBuffer,
        byteLength: Int,
        fieldPath: String,
        scratchPool: BufferPool? = null,
    ): String {
        if (byteLength == 0) return ""
        // At most floor(bits / 5) octets come out.
        val capacity = byteLength * 8 / MIN_CODE_BITS + 1
        val out = scratchPool?.acquire(capacity.bytes) ?: BufferFactory.Default.allocate(capacity.bytes)
        try {
            val from = buffer.position()
            val outLength = Huffman.decode(buffer, from, from + byteLength, out)
            if (outLength < 0) {
                throw DecodeException(
                    fieldPath = fieldPath,
                    bufferPosition = from,
                    expected = "a Huffman string without the EOS symbol, padded with at most 7 one bits",
                    actual = "another $byteLength byte(s)",
                )
            }
            buffer.position(from + byteLength)
            out.resetForRead()
            return out.readQpackText(outLength, fieldPath)
        } finally {
            // The one-shot buffer is ours to give back: wasm's linear memory is not garbage collected.
            if (scratchPool != null) scratchPool.release(out) else out.freeIfNeeded()
        }
    }

    /** Huffman-encodes the UTF-8 octets of [value] into [buffer]: the [huffmanByteLength] bytes of it. */
    fun encode(
        buffer: WriteBuffer,
        value: CharSequence,
    ) {
        var acc = 0L
        var bits = 0
        forEachUtf8Octet(value) { octet ->
            val code = Huffman.codeOf(octet)
            val codeBits = code.toInt() and 31
            acc = (acc shl codeBits) or (code ushr 5)
            bits += codeBits
            while (bits >= 8) {
                bits -= 8
                buffer.writeByte((acc ushr bits).toByte())
            }
        }
        Huffman.pad(acc, bits, buffer)
    }

    /**
     * Number of bytes [encode] emits for [value]. Lets the field-section codec choose Huffman only when it
     * is strictly shorter than the raw UTF-8 length.
     */
    fun huffmanByteLength(value: CharSequence): Int {
        var bits = 0L
        forEachUtf8Octet(value) { bits += Huffman.bitsOf(it) }
        return ((bits + 7) / 8).toInt()
    }

    /**
     * Invokes [action] for each UTF-8 octet of [value] without allocating a buffer or ByteArray.
     * The octets both [encode] and [huffmanByteLength] give the code.
     *
     * The octets are exactly the ones `writeText(value, Utf8.Lenient)` emits and `Utf8.Lenient.size()`
     * counts, which is what lets the Huffman and raw branches of a string literal be compared and
     * length-prefixed with the same arithmetic. That includes **substituting U+FFFD for an unpaired
     * surrogate**: encoding such a char as itself would emit a 3-byte CESU-8 sequence (`ED A0 80`
     * for a lone `D800`) that is not well-formed UTF-8, so the peer — or our own [decode], which
     * validates — would reject a literal we generated. Both forms cost 3 octets, so this is a
     * change of bytes, never of length.
     */
    private inline fun forEachUtf8Octet(
        value: CharSequence,
        action: (Int) -> Unit,
    ) {
        var i = 0
        while (i < value.length) {
            val c = value[i].code
            when {
                c < 0x80 -> action(c)
                c < 0x800 -> {
                    action(0xC0 or (c shr 6))
                    action(0x80 or (c and 0x3F))
                }
                c in 0xD800..0xDBFF && i + 1 < value.length && value[i + 1].code in 0xDC00..0xDFFF -> {
                    val codePoint = 0x10000 + ((c - 0xD800) shl 10) + (value[i + 1].code - 0xDC00)
                    action(0xF0 or (codePoint shr 18))
                    action(0x80 or ((codePoint shr 12) and 0x3F))
                    action(0x80 or ((codePoint shr 6) and 0x3F))
                    action(0x80 or (codePoint and 0x3F))
                    i++ // consume the low surrogate
                }
                else -> {
                    // Unpaired surrogates substitute; every other BMP char encodes as itself.
                    val cp = if (c in 0xD800..0xDFFF) REPLACEMENT_CHAR else c
                    action(0xE0 or (cp shr 12))
                    action(0x80 or ((cp shr 6) and 0x3F))
                    action(0x80 or (cp and 0x3F))
                }
            }
            i++
        }
    }
}
