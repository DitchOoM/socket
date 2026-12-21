package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.http.valueBytes
import com.ditchoom.sansio.Fields

/**
 * What a message's `content-length` says about its content (RFC 9114 §4.1.2): nothing, or an exact byte count.
 * [accept] is told each piece of content as it arrives and [end] the end of the message; either raises the stream
 * error a body that disagrees with its length is, so a message short of its length can never read as complete.
 */
internal sealed interface BodyBound {
    fun accept(bytes: Int)

    fun end()

    /** No length to hold the content to: none declared, or a message that has no content whatever it declares. */
    data object Unbounded : BodyBound {
        override fun accept(bytes: Int) = Unit

        override fun end() = Unit
    }

    /** A bound settled on its first use, for a message whose method is learned after its head is read. */
    class Late(
        private val settle: () -> BodyBound,
    ) : BodyBound {
        private val settled by lazy(LazyThreadSafetyMode.NONE) { settle() }

        override fun accept(bytes: Int) = settled.accept(bytes)

        override fun end() = settled.end()
    }

    class Exactly(
        private val declared: Long,
    ) : BodyBound {
        private var received = 0L

        override fun accept(bytes: Int) {
            received += bytes
            if (received > declared) throw Http3StreamException(Http3Fault.ContentLengthMismatch(declared, received))
        }

        override fun end() {
            if (received != declared) throw Http3StreamException(Http3Fault.ContentLengthMismatch(declared, received))
        }
    }
}

/**
 * The malformed-message rules of RFC 9114 §4.1.2, §4.2 and §4.3, one pass over a decoded field section. Every
 * violation is an [Http3Violation] of `H3_MESSAGE_ERROR`: a stream error, never the connection's.
 */
internal object Http3MessageRules {
    private const val ABSENT = 0
    private const val PRESENT = 1
    private const val EMPTY = 2

    private val REQUEST_PSEUDO = listOf(":method", ":scheme", ":authority", ":path", ":protocol")
    private val REQUEST_MANDATORY = listOf(":method", ":scheme", ":path")
    private val CONNECT_MANDATORY = listOf(":method", ":authority")

    /** A request's, or a PUSH_PROMISE's, field section: the request pseudo-headers, then lower-case regular fields. */
    fun request(fields: List<QpackHeaderField>): BodyBound {
        var method: String? = null
        val scanned = scan(fields, REQUEST_PSEUDO) { if (it.name == ":method") method = it.value }
        val connect = method == "CONNECT" && fields.none { it.name == ":protocol" }
        // §4.3.1: exactly one :method, :scheme and :path, except a CONNECT, which names its target in :authority alone.
        // (Duplicates are refused by the scan; here only the absent ones.)
        for (mandatory in if (connect) CONNECT_MANDATORY else REQUEST_MANDATORY) {
            if (fields.none { it.name == mandatory }) throw Http3StreamException(Http3Fault.MissingPseudoHeader(mandatory))
        }
        if (connect) {
            // A CONNECT that is not Extended CONNECT names its target alone (§4.4).
            for (field in fields) {
                if (field.name == ":scheme" ||
                    field.name == ":path"
                ) {
                    throw Http3StreamException(Http3Fault.UnexpectedPseudoHeader(field.name))
                }
            }
        }
        checkPath(fields)
        return if (connect) BodyBound.Unbounded else scanned.bound()
    }

    /**
     * What a section may not carry to be sent (§4.2, §10.3): a field name that is not a lower-case token, or a value
     * that could split a message behind an HTTP/1.1 hop. [request] adds the request's empty `:path` (§4.3.1).
     */
    fun checkSendable(
        fields: List<QpackHeaderField>,
        request: Boolean,
    ) {
        for (field in fields) checkField(field.name, field.value)
        if (request) checkPath(fields)
    }

    /**
     * [checkSendable] of [head] (text) followed by [fields] (read as the bytes they are; no String is made of a value). A value
     * that is not UTF-8 is a field the peer could not read.
     */
    fun checkSendable(
        head: List<QpackHeaderField>,
        fields: Fields,
        request: Boolean,
    ) {
        for (i in head.indices) checkField(head[i].name, head[i].value)
        for (i in 0 until fields.size) {
            val name = fields.name(i).text
            checkName(name)
            fields.valueBytes(i) { octets, from, to -> checkValue(name, octets, from, to) }
        }
        if (request) checkPathOf(head, fields)
    }

    // The last :path and :scheme of [head] then [fields], as checkPath reads a list: an empty path of an http(s) request is refused.
    private fun checkPathOf(
        head: List<QpackHeaderField>,
        fields: Fields,
    ) {
        var path = ABSENT
        var web = false
        for (i in head.indices) {
            val field = head[i]
            if (field.name == ":path") {
                path = if (field.value.isEmpty()) EMPTY else PRESENT
            } else if (field.name == ":scheme") {
                web = field.value == "http" || field.value == "https"
            }
        }
        for (i in 0 until fields.size) {
            val name = fields.name(i).text
            if (name == ":path") {
                path = fields.valueBytes(i) { _, from, to -> if (to == from) EMPTY else PRESENT }
            } else if (name == ":scheme") {
                web =
                    fields.valueBytes(i) { octets, from, to -> octetsAre(octets, from, to, "http") || octetsAre(octets, from, to, "https") }
            }
        }
        if (path == EMPTY && web) throw Http3StreamException(Http3Fault.EmptyPseudoHeader(":path"))
    }

    private fun octetsAre(
        value: ReadBuffer,
        from: Int,
        to: Int,
        text: String,
    ): Boolean {
        if (to - from != text.length) return false
        for (i in text.indices) if ((value[from + i].toInt() and 0xFF) != text[i].code) return false
        return true
    }

    /** An http or https request names a path: `:path` is never empty there (RFC 9114 §4.3.1). */
    private fun checkPath(fields: List<QpackHeaderField>) {
        var path: String? = null
        var scheme: String? = null
        for (field in fields) {
            if (field.name == ":path") {
                path = field.value
            } else if (field.name == ":scheme") {
                scheme = field.value
            }
        }
        if (path != null && path.isEmpty() && (scheme == "http" || scheme == "https")) {
            throw Http3StreamException(Http3Fault.EmptyPseudoHeader(":path"))
        }
    }

    /** Field name [name] is a lower-case HTTP token (§4.2, RFC 9110 §5.6.2; a pseudo-header's name leads with `:`); [value] is `field-content` (§10.3, RFC 9110 §5.5) with no space or tab at either end. */
    private fun checkField(
        name: String,
        value: String,
    ) {
        checkName(name)
        val last = value.length - 1
        if (last < 0) return
        // Anything from U+0080 is obs-text (the wire's UTF-8, decoded); below it only HTAB, SP and VCHAR.
        for (c in value) {
            if ((c < ' ' && c != '\t') || c == '\u007f') {
                throw Http3StreamException(Http3Fault.InvalidFieldValue(name, Http3Fault.FieldValueFault.ForbiddenCharacter))
            }
        }
        if (value[0] == ' ' || value[0] == '\t' || value[last] == ' ' || value[last] == '\t') {
            throw Http3StreamException(Http3Fault.InvalidFieldValue(name, Http3Fault.FieldValueFault.EdgeWhitespace))
        }
    }

    private fun checkName(name: String) {
        if (name.isEmpty() || (name.length == 1 && name[0] == ':')) throw Http3StreamException(Http3Fault.InvalidFieldName(name))
        for (i in name.indices) {
            val c = name[i]
            if (c in 'A'..'Z') throw Http3StreamException(Http3Fault.FieldNameNotLowercase(name))
            if (!(isTokenChar(c) || (i == 0 && c == ':'))) throw Http3StreamException(Http3Fault.InvalidFieldName(name))
        }
    }

    /** [checkField]'s rules for a value held as the octets at `[from, to)` of [octets]: well-formed UTF-8 as well, since it is sent as it is. */
    private fun checkValue(
        name: String,
        octets: ReadBuffer,
        from: Int,
        to: Int,
    ) {
        if (to == from) return
        var high = false
        for (i in from until to) {
            val b = octets[i].toInt() and 0xFF
            if ((b < 0x20 && b != 0x09) || b == 0x7F) {
                throw Http3StreamException(Http3Fault.InvalidFieldValue(name, Http3Fault.FieldValueFault.ForbiddenCharacter))
            }
            if (b >= 0x80) high = true
        }
        if (high && !isWellFormedUtf8(octets, from, to)) {
            throw Http3StreamException(Http3Fault.InvalidFieldValue(name, Http3Fault.FieldValueFault.ForbiddenCharacter))
        }
        val first = octets[from].toInt()
        val last = octets[to - 1].toInt()
        if (first == 0x20 || first == 0x09 || last == 0x20 || last == 0x09) {
            throw Http3StreamException(Http3Fault.InvalidFieldValue(name, Http3Fault.FieldValueFault.EdgeWhitespace))
        }
    }

    /** The octets at `[from, to)` are well-formed UTF-8 (RFC 3629): no overlong form, no surrogate, nothing past U+10FFFF. */
    private fun isWellFormedUtf8(
        octets: ReadBuffer,
        from: Int,
        to: Int,
    ): Boolean {
        var i = from
        while (i < to) {
            val b = octets[i].toInt() and 0xFF
            val extra: Int
            var min: Int
            var code: Int
            when {
                b < 0x80 -> {
                    i++
                    continue
                }
                b in 0xC2..0xDF -> {
                    extra = 1
                    min = 0x80
                    code = b and 0x1F
                }
                b in 0xE0..0xEF -> {
                    extra = 2
                    min = 0x800
                    code = b and 0x0F
                }
                b in 0xF0..0xF4 -> {
                    extra = 3
                    min = 0x10000
                    code = b and 0x07
                }
                else -> return false
            }
            if (i + extra >= to) return false
            for (k in 1..extra) {
                val c = octets[i + k].toInt() and 0xFF
                if (c and 0xC0 != 0x80) return false
                code = (code shl 6) or (c and 0x3F)
            }
            if (code < min || code > 0x10FFFF || code in 0xD800..0xDFFF) return false
            i += extra + 1
        }
        return true
    }

    /** RFC 9110 §5.6.2 `tchar`, lower case only (upper case is refused before this is asked). */
    private fun isTokenChar(c: Char): Boolean =
        c in 'a'..'z' ||
            c in '0'..'9' ||
            when (c) {
                '!', '#', '$', '%', '&', '\'', '*', '+', '-', '.', '^', '_', '`', '|', '~' -> true
                else -> false
            }

    /** A response's field section (a final one, [status] its `:status`) answering a request made with [requestMethod]. */
    fun response(
        fields: List<QpackHeaderField>,
        status: Int,
        requestMethod: String,
    ): BodyBound = responseBound(scan(fields, RESPONSE_PSEUDO) {}, status, requestMethod)

    private fun responseBound(
        length: Length,
        status: Int,
        requestMethod: String,
    ): BodyBound {
        // HEAD, 204 and 304 answers, and a CONNECT's tunnel, have no content whatever `content-length` says (§4.1.2).
        val none =
            requestMethod == "HEAD" ||
                status in 100..199 ||
                status == 204 ||
                status == 304 ||
                (requestMethod == "CONNECT" && status in 200..299)
        return if (none) BodyBound.Unbounded else length.bound()
    }

    /**
     * A pushed response's field section (RFC 9114 §4.6): the rules of [response], with the method it answers asked
     * of [promisedMethod] only when its content is read, since its push stream may arrive before the promise that names it.
     */
    fun pushedResponse(
        fields: List<QpackHeaderField>,
        status: Int,
        promisedMethod: () -> String,
    ): BodyBound {
        val length = scan(fields, RESPONSE_PSEUDO) {}
        return BodyBound.Late { responseBound(length, status, promisedMethod()) }
    }

    /** A trailer section: regular fields only, so no pseudo-header at all (§4.3). */
    fun trailers(fields: List<QpackHeaderField>) {
        scan(fields, emptyList()) {}
    }

    private val RESPONSE_PSEUDO = listOf(":status")

    /** The `content-length` a scan found: none, or its value. */
    private class Length(
        val declared: Long,
        val present: Boolean,
    ) {
        fun bound(): BodyBound = if (present) BodyBound.Exactly(declared) else BodyBound.Unbounded
    }

    private inline fun scan(
        fields: List<QpackHeaderField>,
        allowedPseudo: List<String>,
        onPseudo: (QpackHeaderField) -> Unit,
    ): Length {
        var regular = false
        var declared = 0L
        var present = false
        var seen = 0 // bit i: the i-th allowed pseudo-header (in iteration order) has appeared
        for (field in fields) {
            val name = field.name
            checkField(name, field.value)
            if (name.startsWith(':')) {
                if (name !in allowedPseudo) throw Http3StreamException(Http3Fault.UnexpectedPseudoHeader(name))
                if (regular) throw Http3StreamException(Http3Fault.PseudoHeaderAfterRegularField(name))
                val bit = 1 shl allowedPseudo.indexOf(name)
                if (seen and bit != 0) throw Http3StreamException(Http3Fault.DuplicatePseudoHeader(name))
                seen = seen or bit
                onPseudo(field)
                continue
            }
            regular = true
            when (name) {
                "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade" ->
                    throw Http3StreamException(Http3Fault.ConnectionSpecificField(name))
                "te" -> if (field.value.trim() != "trailers") throw Http3StreamException(Http3Fault.ConnectionSpecificField(name))
                "content-length" -> {
                    val value = contentLength(field.value)
                    if (present && value != declared) throw Http3StreamException(Http3Fault.InvalidContentLength(field.value))
                    declared = value
                    present = true
                }
            }
        }
        return Length(declared, present)
    }

    /** One `content-length` value: digits, or a list of digits that all agree (RFC 9110 §8.6). */
    private fun contentLength(raw: String): Long {
        var value = -1L
        var start = 0
        while (start <= raw.length) {
            var end = raw.indexOf(',', start)
            if (end < 0) end = raw.length
            val one = digits(raw.substring(start, end).trim(), raw)
            if (value >= 0 && one != value) throw Http3StreamException(Http3Fault.InvalidContentLength(raw))
            value = one
            start = end + 1
        }
        return value
    }

    private fun digits(
        text: String,
        raw: String,
    ): Long {
        if (text.isEmpty() || text.length > 18) throw Http3StreamException(Http3Fault.InvalidContentLength(raw))
        var n = 0L
        for (c in text) {
            if (c !in '0'..'9') throw Http3StreamException(Http3Fault.InvalidContentLength(raw))
            n = n * 10 + (c - '0')
        }
        return n
    }
}

/**
 * Refuses a field section of [fields] that the peer's SETTINGS_MAX_FIELD_SECTION_SIZE ([limit]) says it will not take
 * (RFC 9114 §4.2.2, sized as names + values + 32 per field), before anything of it is sent.
 */
internal fun checkFieldSectionSendable(
    head: List<QpackHeaderField>,
    fields: Fields,
    limit: Long,
) {
    if (limit == Long.MAX_VALUE) return
    var size = 0L
    for (i in head.indices) size += qpackEntrySize(head[i].name, head[i].value)
    for (i in 0 until fields.size) {
        size += Utf8.Lenient.size(fields.name(i).text) + fields.valueBytes(i) { _, from, to -> to - from } + QPACK_ENTRY_OVERHEAD
    }
    if (size > limit) throw Http3StreamException(Http3Fault.FieldSectionExceedsPeerLimit(size.bytes, limit.bytes))
}

internal fun checkFieldSectionSendable(
    fields: List<QpackHeaderField>,
    limit: Long,
) {
    if (limit == Long.MAX_VALUE) return
    var size = 0L
    for (field in fields) size += qpackEntrySize(field.name, field.value)
    if (size > limit) throw Http3StreamException(Http3Fault.FieldSectionExceedsPeerLimit(size.bytes, limit.bytes))
}
