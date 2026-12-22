package com.ditchoom.http.h1

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.NamedFields
import com.ditchoom.http.Syntax
import com.ditchoom.http.quotedStringEnd
import com.ditchoom.outcome.End

/**
 * Removes the chunked coding (RFC 9112 §7.1) from one body after another, handing the content up as runs of bytes in
 * place and the trailer section as fields. As the head parsers: bytes offered again, nothing copied, a sticky failure,
 * confined. A chunk-size line is bounded by [MAX_CHUNK_LINE] bytes, extensions included; the trailer section by
 * [limits], like a head.
 */
@ExperimentalHttpApi
public class ChunkedDecoder(
    limits: HeadLimits,
) {
    @PublishedApi internal val trailers: HeadScanner = HeadScanner(limits, HeadScanner.TRAILERS)

    private var state = SIZE
    private var remaining = 0L
    private var failCode = -1

    // Bytes of the size line in progress already searched for its LF, from its first byte: a line offered again with more
    // behind it is searched from here, not from its start. Zero between lines.
    private var sizeScanned = 0

    /** Where the trailer section starts in what the last step was offered, or -1 when that step read none of one. */
    internal var trailersAt: Int = -1
        private set

    /** The content bytes the last [STEP_DATA] handed up. */
    @PublishedApi internal var pending: Int = 0

    /**
     * Reads from [input] at its position. [data] gets a count of content bytes that start at `input.position()`: read,
     * skip or keep exactly that many (or leave the position where it is and the decoder steps over them). [more] runs
     * when nothing more can be read yet; [done] gets the trailer section (often empty), valid until the next call, with
     * [input] advanced past the body; the next call starts a new body. [failed] gets why the bytes are not chunked.
     *
     * @throws ContentMisread when [data] moved the position by other than its count.
     */
    public inline fun <R> decode(
        input: ReadBuffer,
        data: (length: Int) -> R,
        more: () -> R,
        done: (trailers: NamedFields) -> R,
        failed: (End.Broke) -> R,
    ): R =
        when (step(input)) {
            STEP_DATA -> {
                val at = input.position()
                val length = pending
                val answer = data(length)
                settle(input, at, length)
                answer
            }
            STEP_MORE -> more()
            STEP_DONE -> done(trailers.fields)
            else -> failed(failure())
        }

    @PublishedApi
    internal fun step(input: ReadBuffer): Int {
        trailersAt = -1
        if (failCode >= 0) return STEP_FAILED
        while (true) {
            when (state) {
                SIZE -> {
                    val line = sizeLine(input)
                    if (line != STEP_DONE) return line
                }
                DATA -> {
                    val available = input.remaining()
                    if (available == 0) return STEP_MORE
                    pending = if (remaining < available) remaining.toInt() else available
                    return STEP_DATA
                }
                DATA_END -> {
                    val at = input.position()
                    val available = input.remaining()
                    if (available >= 1 && input[at].toInt() != HeadScanner.CR) return fail(V.CHUNK_DATA_END)
                    if (available < 2) return STEP_MORE
                    if (input[at + 1].toInt() != LF) return fail(V.CHUNK_DATA_END)
                    input.position(at + 2)
                    state = SIZE
                }
                TRAILERS -> {
                    trailersAt = input.position()
                    when (trailers.scan(input)) {
                        HeadScanner.MORE -> return STEP_MORE
                        HeadScanner.FAILED -> return fail(TRAILER_FAILED)
                    }
                    input.position(trailers.base + trailers.headLength)
                    state = SIZE
                    return STEP_DONE
                }
            }
        }
    }

    @PublishedApi
    internal fun settle(
        input: ReadBuffer,
        at: Int,
        length: Int,
    ) {
        val moved = input.position() - at
        if (moved == 0) {
            input.position(at + length)
        } else if (moved != length) {
            throw ContentMisread(length, moved)
        }
        remaining -= length
        if (remaining == 0L) state = DATA_END
    }

    @PublishedApi
    internal fun failure(): End.Broke =
        if (failCode ==
            TRAILER_FAILED
        ) {
            trailers.failure()
        } else {
            HeadScanner.failureOf(failCode)
        }

    private fun fail(code: Int): Int {
        failCode = code
        return STEP_FAILED
    }

    // chunk-size [ chunk-ext ] CRLF; chunk-ext = *( BWS ";" BWS name [ BWS "=" BWS ( token / quoted-string ) ] )
    private fun sizeLine(b: ReadBuffer): Int {
        val ls = b.position()
        val limit = minOf(b.limit(), ls + MAX_CHUNK_LINE)
        val lf = HeadScanner.indexOfLf(b, ls + sizeScanned, limit)
        if (lf < 0) {
            sizeScanned = limit - ls
            return if (sizeScanned >= MAX_CHUNK_LINE) fail(V.OVER_CHUNK_LINE) else STEP_MORE
        }
        sizeScanned = 0
        if (lf == ls || b[lf - 1].toInt() != HeadScanner.CR) return fail(V.BARE_LF)
        val le = lf - 1
        var i = ls
        var size = 0L
        var digits = 0
        while (i < le) {
            val d = hexValue(b[i].toInt())
            if (d < 0) break
            if (size != 0L || d != 0) digits++
            if (digits > MAX_SIZE_DIGITS) return fail(V.CHUNK_SIZE)
            size = size shl 4 or d.toLong()
            i++
        }
        if (i == ls) return fail(if (i < le && b[i].toInt() == HeadScanner.CR) V.BARE_CR else V.CHUNK_SIZE)
        if (i < le) {
            val c = b[i].toInt()
            if (c != SEMICOLON && !HeadScanner.isWs(c)) return fail(if (c == HeadScanner.CR) V.BARE_CR else V.CHUNK_SIZE)
            val ext = extensions(b, i, le)
            if (ext >= 0) return fail(ext)
        }
        b.position(lf + 1)
        if (size == 0L) {
            trailers.restart()
            state = TRAILERS
        } else {
            remaining = size
            state = DATA
        }
        return STEP_DONE
    }

    /** -1 when `[from, to)` is a valid chunk-ext, else a violation code. */
    private fun extensions(
        b: ReadBuffer,
        from: Int,
        to: Int,
    ): Int {
        var i = from
        while (i < to) {
            i = skipWs(b, i, to)
            if (i == to || b[i].toInt() != SEMICOLON) return extViolation(b, i, to)
            i = skipWs(b, i + 1, to)
            val nameStart = i
            while (i < to && Syntax.isTchar(b[i].toInt() and 0xFF)) i++
            if (i == nameStart) return extViolation(b, i, to)
            val afterName = skipWs(b, i, to)
            if (afterName == to || b[afterName].toInt() != EQUALS) {
                i = afterName
                continue
            }
            i = skipWs(b, afterName + 1, to)
            if (i < to && b[i].toInt() == QUOTE) {
                val close = quotedStringEnd(b, i, to)
                if (close < 0) return extViolation(b, i, to)
                i = close
            } else {
                val valueStart = i
                while (i < to && Syntax.isTchar(b[i].toInt() and 0xFF)) i++
                if (i == valueStart) return extViolation(b, i, to)
            }
        }
        return -1
    }

    private fun extViolation(
        b: ReadBuffer,
        at: Int,
        to: Int,
    ): Int {
        for (k in at until to) if (b[k].toInt() == HeadScanner.CR) return V.BARE_CR
        return V.CHUNK_EXT
    }

    override fun toString(): String = "ChunkedDecoder(state=$state, remaining=$remaining)"

    public companion object {
        /** The bound on one chunk-size line, extensions and CRLF included. */
        public const val MAX_CHUNK_LINE: Int = HeadScanner.MAX_CHUNK_LINE

        @PublishedApi internal const val STEP_MORE: Int = 0

        @PublishedApi internal const val STEP_DATA: Int = 1

        @PublishedApi internal const val STEP_DONE: Int = 2

        @PublishedApi internal const val STEP_FAILED: Int = 3

        private const val SIZE = 0
        private const val DATA = 1
        private const val DATA_END = 2
        private const val TRAILERS = 3

        private const val TRAILER_FAILED = 1000

        // 15 significant hex digits is 2^60 − 1, inside a Long with room; RFC 9112 §7.1 asks for no overflow.
        private const val MAX_SIZE_DIGITS = 15
        private const val LF = 0x0A
        private const val SEMICOLON = 0x3B
        private const val EQUALS = 0x3D
        private const val QUOTE = 0x22

        private fun hexValue(c: Int): Int =
            when (c) {
                in 0x30..0x39 -> c - 0x30
                in 0x41..0x46 -> c - 0x37
                in 0x61..0x66 -> c - 0x57
                else -> -1
            }

        private fun skipWs(
            b: ReadBuffer,
            from: Int,
            to: Int,
        ): Int {
            var i = from
            while (i < to && HeadScanner.isWs(b[i].toInt())) i++
            return i
        }
    }
}

/** A chunked decoder's `data` call moved the position by [moved] bytes where it was handed [length]. */
@ExperimentalHttpApi
public class ContentMisread(
    public val length: Int,
    public val moved: Int,
) : IllegalStateException() {
    override fun toString(): String = "ContentMisread(length=$length, moved=$moved)"
}
