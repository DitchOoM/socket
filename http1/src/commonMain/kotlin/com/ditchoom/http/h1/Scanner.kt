package com.ditchoom.http.h1

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldLengths
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.HttpLimit
import com.ditchoom.http.Method
import com.ditchoom.http.NamedFields
import com.ditchoom.http.Syntax
import com.ditchoom.http.TargetRead
import com.ditchoom.http.copyField
import com.ditchoom.http.isTargetOctet
import com.ditchoom.http.latin1Of
import com.ditchoom.http.viewOf
import com.ditchoom.outcome.End
import com.ditchoom.sansio.FieldIndexOutOfRange
import com.ditchoom.sansio.FieldName

/**
 * The field lines of one head or trailer section, as offsets into the bytes they were read from: no copy, no string. A
 * known name is its well-known id; an unknown one is built only when asked for. Valid until the parser's next call.
 */
@ExperimentalHttpApi
internal class FieldTable(
    private val maxFields: Int,
) : NamedFields {
    var buffer: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    var base: Int = 0
    var count: Int = 0
    private var ids = IntArray(minOf(16, maxFields))
    private var nameStarts = IntArray(ids.size)
    private var nameEnds = IntArray(ids.size)
    private var valueStarts = IntArray(ids.size)
    private var valueEnds = IntArray(ids.size)

    override val size: Int get() = count

    override fun name(index: Int): FieldName {
        requireIndex(index)
        val id = ids[index]
        return if (id >=
            0
        ) {
            FieldNames.byId(id)
        } else {
            FieldName(latin1Of(buffer, base + nameStarts[index], base + nameEnds[index]).lowercase())
        }
    }

    override fun value(index: Int): ReadBuffer {
        requireIndex(index)
        return viewOf(buffer, base + valueStarts[index], base + valueEnds[index])
    }

    override fun nameIs(
        index: Int,
        name: FieldName,
    ): Boolean {
        requireIndex(index)
        val id = ids[index]
        if (id >= 0) return FieldNames.byId(id).text.equals(name.text, ignoreCase = true)
        val from = base + nameStarts[index]
        val text = name.text
        if (text.length != nameEnds[index] - nameStarts[index]) return false
        for (i in text.indices) if (Syntax.lower(buffer[from + i].toInt() and 0xFF) != Syntax.lower(text[i].code)) return false
        return true
    }

    override fun octets(index: Int): Int {
        val id = ids[index]
        val name = if (id >= 0) FieldNames.byId(id).text.length else nameEnds[index] - nameStarts[index]
        return name + valueEnds[index] - valueStarts[index]
    }

    override fun copyTo(
        index: Int,
        to: WriteBuffer,
    ): FieldLengths {
        requireIndex(index)
        val id = ids[index]
        val from = base + valueStarts[index]
        val until = base + valueEnds[index]
        return if (id >= 0) {
            copyField(FieldNames.byId(id).text, buffer, from, until, to)
        } else {
            copyField(buffer, base + nameStarts[index], base + nameEnds[index], from, until, to)
        }
    }

    fun id(index: Int): Int = ids[index]

    fun valueStart(index: Int): Int = base + valueStarts[index]

    fun valueEnd(index: Int): Int = base + valueEnds[index]

    fun add(
        id: Int,
        nameStart: Int,
        nameEnd: Int,
        valueStart: Int,
        valueEnd: Int,
    ) {
        if (count == ids.size) grow()
        ids[count] = id
        nameStarts[count] = nameStart
        nameEnds[count] = nameEnd
        valueStarts[count] = valueStart
        valueEnds[count] = valueEnd
        count++
    }

    override fun toString(): String = "Fields(size=$count)"

    private fun requireIndex(index: Int) {
        if (index !in 0 until count) throw FieldIndexOutOfRange(index, count)
    }

    private fun grow() {
        val n = minOf(ids.size * 2, maxFields)
        ids = ids.copyOf(n)
        nameStarts = nameStarts.copyOf(n)
        nameEnds = nameEnds.copyOf(n)
        valueStarts = valueStarts.copyOf(n)
        valueEnds = valueEnds.copyOf(n)
    }
}

/**
 * Reads one head (a request, a response, or a trailer section) line by line from bytes that are offered again, with
 * more after them, until the empty line. Remembers how far it scanned and every line it read as offsets from the head's
 * first byte, so a head split anywhere costs one pass and no copy. What it found is valid until the call after DONE.
 */
@ExperimentalHttpApi
@PublishedApi
internal class HeadScanner(
    private val limits: HeadLimits,
    private val role: Int,
) {
    val fields = FieldTable(limits.maxFields)
    private val headMax = limits.maxHeadBytes.toIntClamped()
    private var scanned = 0
    private var lineStart = 0

    // START (no start line yet), FIELDS, then COMPLETE once the empty line was read; a trailer section has no start line.
    private var phase = if (role == TRAILERS) FIELDS else START

    /** The head's length once DONE: the bytes it took, empty line included. */
    var headLength: Int = 0
        private set

    // Start line, as offsets from the head's first byte. Request: method, target. Response: status, reason.
    var methodId: Int = 0
        private set
    var methodStart: Int = 0
        private set
    var methodEnd: Int = 0
        private set
    var targetStart: Int = 0
        private set
    var targetEnd: Int = 0
        private set

    /** The form of the target, as an index of [com.ditchoom.http.TargetForm.entries]. */
    var targetForm: Int = 0
        private set

    /** Where the authority the target names stands, counted as [targetStart] is; both the same when it names none. */
    var authorityStart: Int = 0
        private set
    var authorityEnd: Int = 0
        private set
    var major: Int = 1
        private set
    var minor: Int = 1
        private set
    var statusCode: Int = 200
        private set
    var reasonStart: Int = 0
        private set
    var reasonEnd: Int = 0
        private set

    private var failCode = -1

    val failed: Int get() = failCode

    /** The bytes the head was read from; with [base], where it starts. */
    val buffer: ReadBuffer get() = fields.buffer
    val base: Int get() = fields.base

    fun scan(input: ReadBuffer): Int {
        if (failCode >= 0) return FAILED
        if (phase == COMPLETE) restart()
        fields.buffer = input
        fields.base = input.position()
        val base = fields.base
        val limit = input.limit()
        while (true) {
            val lf = indexOfLf(input, base + scanned, limit)
            if (lf < 0) {
                scanned = limit - base
                return if (scanned >= headMax) fail(V.OVER_HEAD_BYTES) else MORE
            }
            val next = lf - base + 1
            if (next > headMax) return fail(V.OVER_HEAD_BYTES)
            scanned = next
            val ls = base + lineStart
            if (lf == ls || input[lf - 1].toInt() != CR) return fail(V.BARE_LF)
            val le = lf - 1
            lineStart = next
            if (le == ls) {
                if (phase == FIELDS) {
                    headLength = next
                    phase = COMPLETE
                    return DONE
                }
                if (role == REQUEST) continue // RFC 9112 §2.2: empty lines before a request line are ignored
                return fail(V.STATUS_LINE)
            }
            val violation =
                when {
                    phase == FIELDS -> fieldLine(input, base, ls, le)
                    role == REQUEST -> requestLine(input, base, ls, le)
                    else -> statusLine(input, base, ls, le)
                }
            if (violation >= 0) return fail(violation)
            phase = FIELDS
        }
    }

    /** Records [code] as this scanner's sticky failure. */
    fun fail(code: Int): Int {
        failCode = code
        return FAILED
    }

    /** The failure recorded, as an end: a violation or a bound overrun. */
    fun failure(): End.Broke =
        when (failCode) {
            V.OVER_HEAD_BYTES ->
                End.Overrun(
                    if (role == REQUEST && phase == START) HttpLimit.RequestLineBytes else HttpLimit.HeadBytes,
                    limits.maxHeadBytes.inWholeBytes,
                )
            V.OVER_FIELDS -> End.Overrun(HttpLimit.FieldCount, limits.maxFields.toLong())
            else -> failureOf(failCode)
        }

    /** Ready for a new head (a trailer section after a body; the parser restarts itself after DONE). */
    fun restart() {
        scanned = 0
        lineStart = 0
        phase = if (role == TRAILERS) FIELDS else START
        fields.count = 0
    }

    private fun fieldLine(
        b: ReadBuffer,
        base: Int,
        ls: Int,
        le: Int,
    ): Int {
        val first = b[ls].toInt() and 0xFF
        if (first == SP || first == HTAB) return if (fields.count == 0 && role != TRAILERS) V.WS_FIRST_FIELD else V.OBS_FOLD
        var i = ls
        while (i < le) {
            val c = b[i].toInt() and 0xFF
            if (c == COLON) break
            if (!Syntax.isTchar(c)) {
                if (c == SP || c == HTAB) {
                    var j = i
                    while (j < le && (b[j].toInt() == SP || b[j].toInt() == HTAB)) j++
                    return if (j < le && b[j].toInt() == COLON) V.WS_COLON else V.FIELD_NAME
                }
                return if (c == CR) V.BARE_CR else V.FIELD_NAME
            }
            i++
        }
        if (i == le || i == ls) return V.FIELD_NAME
        val nameEnd = i
        var vs = i + 1
        while (vs < le && isWs(b[vs].toInt())) vs++
        var ve = le
        while (ve > vs && isWs(b[ve - 1].toInt())) ve--
        var j = vs
        // Eight octets a read while none is a control or DEL (the common value), then one by one.
        while (j + 8 <= ve && plainOctets(b.getLong(j))) j += 8
        while (j < ve) {
            val c = b[j].toInt() and 0xFF
            if (!Syntax.isFieldValueOctet(c)) return if (c == CR) V.BARE_CR else V.FIELD_VALUE
            j++
        }
        if (fields.count == limits.maxFields) return V.OVER_FIELDS
        fields.add(FieldNames.idOf(b, ls, nameEnd), ls - base, nameEnd - base, vs - base, ve - base)
        return -1
    }

    private fun requestLine(
        b: ReadBuffer,
        base: Int,
        ls: Int,
        le: Int,
    ): Int {
        var i = ls
        while (i < le) {
            val c = b[i].toInt() and 0xFF
            if (c == SP) break
            if (!Syntax.isTchar(c)) return if (c == CR) V.BARE_CR else V.METHOD
            i++
        }
        if (i == ls) return V.METHOD
        if (i == le) return V.REQUEST_LINE
        val ts = i + 1
        var j = ts
        while (j < le) {
            val c = b[j].toInt() and 0xFF
            if (c == SP) break
            if (!isTargetOctet(c)) return if (c == CR) V.BARE_CR else V.TARGET
            if (c == PERCENT && (j + 2 >= le || !isHexOctet(b[j + 1].toInt()) || !isHexOctet(b[j + 2].toInt()))) return V.TARGET
            j++
        }
        if (j == ts || j == le) return V.REQUEST_LINE
        val version = version(b, j + 1, le)
        if (version < 0) return if (le - (j + 1) > 8 && b[j + 9].toInt() == SP) V.REQUEST_LINE else V.VERSION
        if (version / 10 != 1) return V.UNSUPPORTED_VERSION
        methodId = internMethod(b, ls, i)
        // A method this library does not know is neither CONNECT nor OPTIONS, so its target takes the form GET's does.
        val method = if (methodId >= 0) Method.Registered[methodId] else Method.Get
        TargetRead.of(method, b, ts, j).fold(
            read = { form, start, end ->
                targetForm = form
                authorityStart = ts - base + start
                authorityEnd = ts - base + end
            },
            invalid = { return V.TARGET },
        )
        methodStart = ls - base
        methodEnd = i - base
        targetStart = ts - base
        targetEnd = j - base
        major = version / 10
        minor = version % 10
        return -1
    }

    private fun statusLine(
        b: ReadBuffer,
        base: Int,
        ls: Int,
        le: Int,
    ): Int {
        if (le - ls < 12) return V.STATUS_LINE
        val version = version(b, ls, ls + 8)
        if (version < 0) return V.STATUS_LINE
        if (version / 10 != 1) return V.UNSUPPORTED_VERSION
        if (b[ls + 8].toInt() != SP) return V.STATUS_LINE
        var code = 0
        for (k in ls + 9 until ls + 12) {
            val d = b[k].toInt() - '0'.code
            if (d !in 0..9) return V.STATUS_LINE
            code = code * 10 + d
        }
        if (code !in 100..599) return V.STATUS_LINE
        var rs = ls + 12
        if (rs < le) {
            if (b[rs].toInt() != SP) return V.STATUS_LINE
            rs++
            for (k in rs until le) {
                val c = b[k].toInt() and 0xFF
                if (!Syntax.isFieldValueOctet(c)) return if (c == CR) V.BARE_CR else V.STATUS_LINE
            }
        }
        statusCode = code
        reasonStart = rs - base
        reasonEnd = le - base
        major = version / 10
        minor = version % 10
        return -1
    }

    @PublishedApi
    internal companion object {
        const val MORE = 0
        const val DONE = 1
        const val FAILED = 2

        const val START = 0
        const val FIELDS = 1
        const val COMPLETE = 2

        const val REQUEST = 0
        const val RESPONSE = 1
        const val TRAILERS = 2

        /** The bound on one chunk-size line, extensions included. */
        const val MAX_CHUNK_LINE = 4096

        const val SP = 0x20
        const val HTAB = 0x09
        const val COLON = 0x3A
        const val PERCENT = 0x25
        const val CR = 0x0D
        private const val LF: Byte = 0x0A

        /** A violation [code], or the chunk-line overrun, as an end. */
        fun failureOf(code: Int): End.Broke =
            if (code == V.OVER_CHUNK_LINE) {
                End.Overrun(HttpLimit.ChunkLineBytes, MAX_CHUNK_LINE.toLong())
            } else {
                violations[code]
            }

        fun isWs(c: Int): Boolean = c == SP || c == HTAB

        fun isHexOctet(c: Int): Boolean = c in 0x30..0x39 || c in 0x41..0x46 || c in 0x61..0x66

        /** The absolute index of the first LF in `[from, limit)` of [b], or -1; [b]'s position is left as it was. */
        fun indexOfLf(
            b: ReadBuffer,
            from: Int,
            limit: Int,
        ): Int {
            if (from >= limit) return -1
            val position = b.position()
            val bufferLimit = b.limit()
            b.setLimit(limit)
            b.position(from)
            val at = b.indexOf(LF)
            b.setLimit(bufferLimit)
            b.position(position)
            return if (at < 0) -1 else from + at
        }

        /** `HTTP/D.D` at `[from, to)` as major * 10 + minor, or -1. Case-sensitive (RFC 9112 §2.3). */
        fun version(
            b: ReadBuffer,
            from: Int,
            to: Int,
        ): Int {
            if (to - from != 8) return -1
            if (b[from].toInt() != 'H'.code ||
                b[from + 1].toInt() != 'T'.code ||
                b[from + 2].toInt() != 'T'.code ||
                b[from + 3].toInt() != 'P'.code ||
                b[from + 4].toInt() != '/'.code ||
                b[from + 6].toInt() != '.'.code
            ) {
                return -1
            }
            val major = b[from + 5].toInt() - '0'.code
            val minor = b[from + 7].toInt() - '0'.code
            if (major !in 0..9 || minor !in 0..9) return -1
            return major * 10 + minor
        }

        /** The index in [Method.Registered] of the method at `[from, to)`, compared with case, or -1. */
        fun internMethod(
            b: ReadBuffer,
            from: Int,
            to: Int,
        ): Int {
            val registered = Method.Registered
            for (k in registered.indices) {
                val token = registered[k].token
                if (token.length != to - from) continue
                var same = true
                for (i in token.indices) {
                    if (b[from + i].toInt() != token[i].code) {
                        same = false
                        break
                    }
                }
                if (same) return k
            }
            return -1
        }
    }
}

private const val ONES = 0x0101010101010101L
private const val HIGHS = -0x7F7F7F7F7F7F7F80L // 0x8080808080808080

/**
 * Whether none of the eight octets of [word] is below SP or DEL, in either byte order: every such word is field value
 * octets. A word this answers false for may still be valid (HTAB) and is checked octet by octet.
 */
internal fun plainOctets(word: Long): Boolean {
    // An octet below 0x20, or (after xor with DEL) zero, sets its high bit here; obs-text (0x80+) never does.
    val below = (word - ONES * HeadScanner.SP) and word.inv() and HIGHS
    val del = word xor (ONES * 0x7F)
    val isDel = (del - ONES) and del.inv() and HIGHS
    return (below or isDel) == 0L
}
