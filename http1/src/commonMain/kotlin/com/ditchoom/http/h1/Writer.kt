@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.http.AuthorityRules
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InvalidSyntax
import com.ditchoom.http.RequestHead
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.checkField
import com.ditchoom.http.count
import com.ditchoom.http.valueBytes
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put

/**
 * Writes HTTP/1.1 heads and the chunked coding's framing. Each write is whole or nothing: [Put.Full] when [WriteBuffer]
 * has less room than the [size] the unit needs, and nothing was written. A head that would frame its body two ways, or
 * that a parser of this library would refuse, is refused here with a typed exception before a byte is written: this
 * side never sends what it would reject.
 */
@ExperimentalHttpApi
public object H1Writer {
    /** The bytes [head] takes on the wire. */
    public fun size(head: RequestHead): Int = lineSize(head) + fieldsSize(head.fields) + 2

    /** The bytes the request line of [head] takes. */
    internal fun lineSize(head: RequestHead): Int = head.method.token.length + 1 + head.target.text.length + 1 + VERSION_BYTES + 2

    /** The bytes [head] takes on the wire. */
    public fun size(head: ResponseHead): Int = VERSION_BYTES + 1 + 3 + 1 + head.status.reasonPhrase.length + 2 + fieldsSize(head.fields) + 2

    /**
     * Writes [head]: request line, field lines, empty line.
     *
     * @throws NotHttp1 when [head]'s version is not 1.x.
     * @throws FramingConflict when its fields hold both Content-Length and Transfer-Encoding.
     * @throws HostRequired when an HTTP/1.1 request has no Host, or more than one.
     * @throws InvalidSyntax when a field name or value breaks RFC 9110 §5, or Host is no `uri-host [":" port]` (§7.2) or names another host or port than an absolute-form target (§3.2.2).
     */
    public fun write(
        head: RequestHead,
        out: WriteBuffer,
    ): Put = writeRequest(head, NO_LINE, out)

    /** As [write], with the field line [added] ([NO_LINE] or [CHUNKED_LINE]) after [head]'s own. */
    internal fun writeRequest(
        head: RequestHead,
        added: Int,
        out: WriteBuffer,
    ): Put {
        checkVersion(head.version)
        checkFields(head.fields)
        val hosts = head.fields.count(FieldNames.Host)
        if (hosts > 1 || (hosts == 0 && head.version.minor >= 1)) throw HostRequired(hosts)
        AuthorityRules.checkSent(head)
        val size = size(head) + addedSize(added)
        if (out.remaining() < size) return Put.Full
        ascii(out, head.method.token)
        out.writeByte(SP)
        ascii(out, head.target.text)
        out.writeByte(SP)
        version(out, head.version)
        crlf(out)
        fieldLines(out, head.fields)
        if (added == CHUNKED_LINE) {
            ascii(out, CHUNKED_FIELD)
            crlf(out)
        }
        crlf(out)
        return Put.Taken
    }

    internal fun addedSize(added: Int): Int = if (added == CHUNKED_LINE) CHUNKED_FIELD.length + 2 else 0

    /**
     * Writes [head]: status line with the status's registered reason phrase, field lines, empty line.
     *
     * @throws NotHttp1 when [head]'s version is not 1.x.
     * @throws FramingConflict when its fields hold both Content-Length and Transfer-Encoding.
     * @throws InvalidSyntax when a field name or value breaks RFC 9110 §5.
     */
    public fun write(
        head: ResponseHead,
        out: WriteBuffer,
    ): Put {
        checkResponse(head)
        return writeResponse(head, NO_LINE, 0L, out)
    }

    /** What [write] refuses [head] for, thrown before a byte is written. */
    internal fun checkResponse(head: ResponseHead) {
        checkVersion(head.version)
        checkFields(head.fields)
    }

    /** As [write] for a [head] already checked, with the field lines [added] (a mask of the `ADD_` lines) after its own; [length] is what `ADD_LENGTH` says. */
    internal fun writeResponse(
        head: ResponseHead,
        added: Int,
        length: Long,
        out: WriteBuffer,
    ): Put {
        if (out.remaining() < size(head) + responseAddedSize(added, length)) return Put.Full
        version(out, head.version)
        out.writeByte(SP)
        val code = head.status.code
        out.writeByte(('0'.code + code / 100).toByte())
        out.writeByte(('0'.code + code / 10 % 10).toByte())
        out.writeByte(('0'.code + code % 10).toByte())
        out.writeByte(SP) // RFC 9112 §4: sent even when the reason phrase is empty
        ascii(out, head.status.reasonPhrase)
        crlf(out)
        fieldLines(out, head.fields)
        if (added and ADD_LENGTH_ZERO != 0) line(out, LENGTH_ZERO_FIELD)
        if (added and ADD_LENGTH != 0) lengthLine(out, length)
        if (added and ADD_CHUNKED != 0) line(out, CHUNKED_FIELD)
        if (added and ADD_CLOSE != 0) line(out, CLOSE_FIELD)
        if (added and ADD_KEEP_ALIVE != 0) line(out, KEEP_ALIVE_FIELD)
        crlf(out)
        return Put.Taken
    }

    /** A head of this size or more does not wait for room in the outlet, which may never have as much. */
    internal const val LARGE: Int = 8 * 1024

    /**
     * [size] bytes that [write] writes, linked as memory of their own from [memory] when they are [LARGE] or more; else they wait for the
     * outlet's room. [Put.Full] changes nothing.
     */
    internal inline fun linkLarge(
        size: Int,
        memory: BufferFactory,
        out: Outlet,
        write: (WriteBuffer) -> Unit,
    ): Put {
        if (size < LARGE) return Put.Full
        val whole = memory.allocate(size.bytes)
        write(whole)
        whole.resetForRead()
        val piece = byteSegmentsOfChunk(whole)
        if (out.link(piece, Mark.None) == Put.Taken) return Put.Taken
        piece.close()
        return Put.Full
    }

    /** The bytes the lines of [added] take. */
    internal fun responseAddedSize(
        added: Int,
        length: Long,
    ): Int {
        var n = 0
        if (added and ADD_LENGTH != 0) n += LENGTH_NAME.length + decimalDigits(length) + 2
        if (added and ADD_LENGTH_ZERO != 0) n += LENGTH_ZERO_FIELD.length + 2
        if (added and ADD_CHUNKED != 0) n += CHUNKED_FIELD.length + 2
        if (added and ADD_CLOSE != 0) n += CLOSE_FIELD.length + 2
        if (added and ADD_KEEP_ALIVE != 0) n += KEEP_ALIVE_FIELD.length + 2
        return n
    }

    /** The interim answer to `Expect: 100-continue` (RFC 9110 §10.1.1). */
    internal fun writeContinue(out: WriteBuffer): Put {
        if (out.remaining() < CONTINUE_LINE.length + 4) return Put.Full
        line(out, CONTINUE_LINE)
        crlf(out)
        return Put.Taken
    }

    /**
     * A server's answer to a request it cannot read: [status], no content, and `connection: close` (RFC 9112 §2.2: the
     * connection closes after it).
     */
    internal fun writeRejection(
        status: com.ditchoom.http.Status,
        out: WriteBuffer,
    ): Put {
        val reason = status.reasonPhrase
        val size = VERSION_BYTES + 5 + reason.length + 2 + LENGTH_ZERO_FIELD.length + 2 + CLOSE_FIELD.length + 2 + 2
        if (out.remaining() < size) return Put.Full
        ascii(out, "HTTP/1.1 ")
        val code = status.code
        out.writeByte(('0'.code + code / 100).toByte())
        out.writeByte(('0'.code + code / 10 % 10).toByte())
        out.writeByte(('0'.code + code % 10).toByte())
        out.writeByte(SP)
        ascii(out, reason)
        crlf(out)
        line(out, LENGTH_ZERO_FIELD)
        line(out, CLOSE_FIELD)
        crlf(out)
        return Put.Taken
    }

    private fun decimalDigits(value: Long): Int {
        var digits = 1
        var left = value / 10
        while (left != 0L) {
            digits++
            left /= 10
        }
        return digits
    }

    private fun lengthLine(
        out: WriteBuffer,
        length: Long,
    ) {
        ascii(out, LENGTH_NAME)
        var unit = 1L
        repeat(decimalDigits(length) - 1) { unit *= 10 }
        // per-byte: a digit of a number, at most nineteen
        while (unit != 0L) {
            out.writeByte(('0'.code + (length / unit % 10).toInt()).toByte())
            unit /= 10
        }
        crlf(out)
    }

    private fun line(
        out: WriteBuffer,
        text: String,
    ) {
        ascii(out, text)
        crlf(out)
    }

    /** The bytes the line before a chunk of [size] bytes takes. */
    public fun chunkSizeLineSize(size: ByteCount): Int = hexDigits(size.inWholeBytes) + 2

    /**
     * Writes the line before a chunk of [size] content bytes (`<hex> CRLF`). The content follows, then [writeChunkEnd].
     *
     * @throws LengthOutOfRange when [size] is not at least one (the last chunk is [writeLastChunk]).
     */
    public fun writeChunkSizeLine(
        size: Long,
        out: WriteBuffer,
    ): Put {
        if (size < 1) throw LengthOutOfRange(size)
        val digits = hexDigits(size)
        if (out.remaining() < digits + 2) return Put.Full
        for (k in digits - 1 downTo 0) out.writeByte(HEX[((size ushr (4 * k)) and 0xF).toInt()].code.toByte())
        crlf(out)
        return Put.Taken
    }

    /** Writes the CRLF that closes a chunk's content. */
    public fun writeChunkEnd(out: WriteBuffer): Put {
        if (out.remaining() < 2) return Put.Full
        crlf(out)
        return Put.Taken
    }

    /** The bytes the last chunk with [trailers] takes. */
    public fun lastChunkSize(trailers: Fields): Int = 3 + fieldsSize(trailers) + 2

    /**
     * Writes the last chunk, the trailer section and the empty line that ends the body.
     *
     * @throws InvalidSyntax when a trailer name or value breaks RFC 9110 §5.
     */
    public fun writeLastChunk(
        trailers: Fields,
        out: WriteBuffer,
    ): Put {
        checkNames(trailers)
        if (out.remaining() < lastChunkSize(trailers)) return Put.Full
        out.writeByte('0'.code.toByte())
        crlf(out)
        fieldLines(out, trailers)
        crlf(out)
        return Put.Taken
    }

    internal const val NO_LINE = 0
    internal const val CHUNKED_LINE = 1
    internal const val ADD_LENGTH_ZERO = 1
    internal const val ADD_CHUNKED = 2
    internal const val ADD_CLOSE = 4
    internal const val ADD_KEEP_ALIVE = 8
    internal const val ADD_LENGTH = 16
    private const val CHUNKED_FIELD = "transfer-encoding: chunked"
    private const val LENGTH_NAME = "content-length: "
    private const val LENGTH_ZERO_FIELD = "content-length: 0"
    private const val CLOSE_FIELD = "connection: close"
    private const val KEEP_ALIVE_FIELD = "connection: keep-alive"
    private const val CONTINUE_LINE = "HTTP/1.1 100 Continue"
    private const val SP: Byte = 0x20
    private const val VERSION_BYTES = 8
    private const val HEX = "0123456789abcdef"

    private fun hexDigits(size: Long): Int = maxOf(1, (64 - size.countLeadingZeroBits() + 3) / 4)

    private fun fieldsSize(fields: Fields): Int {
        var total = 0
        for (i in 0 until fields.size) total += fields.name(i).text.length + 2 + fields.valueBytes(i) { _, from, to -> to - from } + 2
        return total
    }

    private fun checkVersion(version: HttpVersion) {
        if (version.major != 1) throw NotHttp1(version)
    }

    private fun checkFields(fields: Fields) {
        checkNames(fields)
        if (fields.count(FieldNames.ContentLength) > 0 && fields.count(FieldNames.TransferEncoding) > 0) throw FramingConflict()
    }

    private fun checkNames(fields: Fields) {
        for (i in 0 until fields.size) fields.valueBytes(i) { value, from, to -> checkField(fields.name(i), value, from, to) }
    }

    private fun fieldLines(
        out: WriteBuffer,
        fields: Fields,
    ) {
        for (i in 0 until fields.size) {
            ascii(out, fields.name(i).text)
            out.writeByte(':'.code.toByte())
            out.writeByte(SP)
            fields.valueBytes(i) { value, from, to -> out.write(value, from, to - from) }
            crlf(out)
        }
    }

    private fun version(
        out: WriteBuffer,
        version: HttpVersion,
    ) {
        ascii(out, "HTTP/")
        out.writeByte(('0'.code + version.major).toByte())
        out.writeByte('.'.code.toByte())
        out.writeByte(('0'.code + version.minor).toByte())
    }

    private fun ascii(
        out: WriteBuffer,
        text: String,
    ) {
        for (c in text) out.writeByte(c.code.toByte())
    }

    private fun crlf(out: WriteBuffer) {
        out.writeByte(0x0D)
        out.writeByte(0x0A)
    }
}

/** A head of [version] was given to the HTTP/1.1 writer. */
@ExperimentalHttpApi
public class NotHttp1(
    public val version: HttpVersion,
) : IllegalArgumentException() {
    override fun toString(): String = "NotHttp1($version)"
}

/** A head with both Content-Length and Transfer-Encoding (RFC 9112 §6.2: a sender MUST NOT). */
@ExperimentalHttpApi
public class FramingConflict : IllegalArgumentException() {
    override fun toString(): String = "FramingConflict"
}

/** An HTTP/1.1 request with [hosts] Host fields where it needs exactly one (RFC 9112 §3.2). */
@ExperimentalHttpApi
public class HostRequired(
    public val hosts: Int,
) : IllegalArgumentException() {
    override fun toString(): String = "HostRequired(hosts=$hosts)"
}
