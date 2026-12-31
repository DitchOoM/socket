package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.http.Authority
import com.ditchoom.http.AuthorityRules
import com.ditchoom.http.BodyFit
import com.ditchoom.http.FieldNames
import com.ditchoom.http.FieldRules
import com.ditchoom.http.FieldVerdict
import com.ditchoom.http.InvalidSyntax
import com.ditchoom.http.MessageShape
import com.ditchoom.http.NameCase
import com.ditchoom.http.Pseudo
import com.ditchoom.http.PseudoRules
import com.ditchoom.http.PseudoSeen
import com.ditchoom.http.PseudoVerdict
import com.ditchoom.http.RequestAuthority
import com.ditchoom.http.valueBytes
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.http.BodyBound as CoreBodyBound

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

    /** The count-keeping around the shared rule: [declared] holds each piece and the end to [CoreBodyBound] (RFC 9114 §4.1.2). */
    class Exactly(
        private val declared: CoreBodyBound,
        private val count: Long,
    ) : BodyBound {
        private var received = 0L

        override fun accept(bytes: Int) {
            received += bytes
            if (declared.fitAfter(received) !=
                BodyFit.Fits
            ) {
                throw Http3StreamException(Http3Violation.Message.ContentLengthMismatch(count, received))
            }
        }

        override fun end() {
            if (declared.fitAtEnd(received) !=
                BodyFit.Fits
            ) {
                throw Http3StreamException(Http3Violation.Message.ContentLengthMismatch(count, received))
            }
        }
    }
}

/**
 * The malformed-message rules of RFC 9114 §4.1.2, §4.2 and §4.3, one pass over a decoded field section. Every
 * violation is an [Http3Violation] of `H3_MESSAGE_ERROR`: a stream error, never the connection's.
 */
internal object Http3MessageRules {
    private const val AUTHORITY = ":authority"

    /** [authority]: the request has no Host field. */
    private const val NO_HOST = -1

    private const val ABSENT = 0
    private const val PRESENT = 1
    private const val EMPTY = 2

    /** What [request] settled of a request head, before any of it is handed up. */
    sealed interface Request {
        /** A request for [authority], its content held to [bound]. */
        class Plain(
            val bound: BodyBound,
            val authority: RequestAuthority,
        ) : Request

        /** A CONNECT, plain (§4.4) or extended (RFC 9220), to [authority]. */
        class Connect(
            val authority: Authority,
        ) : Request
    }

    /**
     * A request's field section: the request pseudo-headers, then lower-case regular fields, and one authority. A section it
     * refuses is released.
     */
    fun request(section: ReceivedSection): Request =
        section.releasingOnFailure {
            val pseudo = section.pseudo
            val scanned = scan(section, MessageShape.Request)
            val method = section.pseudoValue(":method", { it }, { "" })
            val connect = method == "CONNECT" && pseudo.none { it.name == ":protocol" }
            // §4.3.1: exactly one :method, :scheme and :path, except a CONNECT, which names its target in :authority alone (§4.4).
            // (Duplicates are refused by the scan; here only the absent and the unexpected ones.)
            var seen = PseudoSeen.None
            for (field in pseudo) seen += PseudoRules.pseudoOf(field.name)
            refuse(PseudoRules.checkRequestSet(seen, connect))
            checkPath(pseudo)
            // §4.3.1: `:path` is the path and query, or `*` for an OPTIONS; a URL there would name a second host.
            section.pseudoValue(
                ":path",
                found = { path ->
                    if (!path.startsWith('/') && !(path == "*" && method == "OPTIONS")) {
                        throw Http3StreamException(
                            Http3Violation.Fields.InvalidFieldValue(":path", Http3Violation.Fields.FieldValueFault.ForbiddenCharacter),
                        )
                    }
                },
                absent = { },
            )
            val authority = authority(section)
            if (method != "CONNECT") return@releasingOnFailure Request.Plain(scanned.bound(), authority)
            // A CONNECT names its target in :authority alone (§4.4), an extended one too (RFC 8441 §4).
            if (!seen.has(Pseudo.Authority) || authority !is RequestAuthority.Named) {
                throw Http3StreamException(Http3Violation.PseudoHeaders.MissingPseudoHeader(AUTHORITY))
            }
            Request.Connect(authority.authority)
        }

    /**
     * The authority a request is for (§4.3.1): `:authority`, else Host, each `uri-host [":" port]` and not empty; an http or https request has
     * one.
     */
    private fun authority(section: ReceivedSection): RequestAuthority {
        val fields = section.fields
        return AuthorityRules.withHost(
            fields,
            none = { authority(section, NO_HOST) },
            second = { throw Http3StreamException(Http3Violation.PseudoHeaders.SecondHost) },
            one = { authority(section, it) },
        )
    }

    private fun authority(
        section: ReceivedSection,
        host: Int,
    ): RequestAuthority {
        val fields = section.fields
        val scheme = section.pseudoValue(":scheme", { it }, { "" })
        val named =
            section.pseudoValue(
                AUTHORITY,
                found = { text ->
                    if (text.isEmpty()) throw Http3StreamException(Http3Violation.PseudoHeaders.InvalidAuthority(AUTHORITY))
                    try {
                        RequestAuthority.of(text)
                    } catch (_: InvalidSyntax) {
                        throw Http3StreamException(Http3Violation.PseudoHeaders.InvalidAuthority(AUTHORITY))
                    }
                },
                absent = {
                    if (host == NO_HOST && PseudoRules.isWebScheme(scheme)) {
                        throw Http3StreamException(Http3Violation.PseudoHeaders.MissingAuthority)
                    }
                    RequestAuthority.Unnamed
                },
            )
        if (host == NO_HOST) return named
        return fields.valueOctets(host) { octets, from, to ->
            if (from == to || !AuthorityRules.isAuthority(octets, from, to)) {
                throw Http3StreamException(Http3Violation.PseudoHeaders.InvalidAuthority("host"))
            }
            when (named) {
                RequestAuthority.Unnamed -> RequestAuthority.of(octets, from, to)
                is RequestAuthority.Named -> {
                    if (!AuthorityRules.agree(named.authority.text, octets, from, to, AuthorityRules.defaultPort(scheme))) {
                        throw Http3StreamException(Http3Violation.PseudoHeaders.HostNotAuthority)
                    }
                    named
                }
            }
        }
    }

    /**
     * What a section may not carry to be sent (§4.2, §10.3): a field name that is not a lower-case token, a value
     * that could split a message behind an HTTP/1.1 hop, or a field of an HTTP/1.1 connection. [request] adds the request's empty `:path` (§4.3.1).
     */
    fun checkSendable(
        fields: List<QpackHeaderField>,
        request: Boolean,
    ) {
        for (field in fields) checkSendableField(field)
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
        for (i in head.indices) checkSendableField(head[i])
        for (i in 0 until fields.size) {
            val name = fields.name(i).text
            checkName(name)
            fields.valueBytes(i) { octets, from, to -> checkValue(name, octets, from, to) }
            FieldRules.checkConnectionSpecific(fields, i).refuse(name)
        }
        if (request) checkPathOf(head, fields)
    }

    private fun checkSendableField(field: QpackHeaderField) {
        checkField(field.name, field.value)
        val id = FieldNames.idOf(FieldName(field.name))
        // Of `te` HTTP/3 has the one value that is about trailers.
        val specific = if (id == TE) !field.value.equals(TRAILERS, ignoreCase = true) else FieldRules.isConnectionSpecificName(id)
        if (specific) FieldVerdict.ConnectionSpecific.refuse(field.name)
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
                web = PseudoRules.isWebScheme(field.value)
            }
        }
        for (i in 0 until fields.size) {
            val name = fields.name(i).text
            if (name == ":path") {
                path = fields.valueBytes(i) { _, from, to -> if (to == from) EMPTY else PRESENT }
            } else if (name == ":scheme") {
                web = fields.valueBytes(i) { octets, from, to -> PseudoRules.isWebScheme(octets, from, to) }
            }
        }
        refuse(PseudoRules.checkPath(path == EMPTY, web))
    }

    /** An http or https request names a path: `:path` is never empty there (RFC 9114 §4.3.1). */
    private fun checkPath(fields: List<QpackHeaderField>) {
        var path = ABSENT
        var web = false
        for (field in fields) {
            if (field.name == ":path") {
                path = if (field.value.isEmpty()) EMPTY else PRESENT
            } else if (field.name == ":scheme") {
                web = PseudoRules.isWebScheme(field.value)
            }
        }
        refuse(PseudoRules.checkPath(path == EMPTY, web))
    }

    /** Field name [name] is a lower-case HTTP token (§4.2, RFC 9110 §5.6.2; a pseudo-header's name leads with `:`); [value] is `field-content` (§10.3, RFC 9110 §5.5) with no space or tab at either end. */
    private fun checkField(
        name: String,
        value: String,
    ) {
        checkName(name)
        FieldRules.checkDecodedValue(value).refuse(name)
    }

    private fun checkName(name: String) {
        FieldRules.checkName(name, NameCase.Lower, from = if (name.startsWith(':')) 1 else 0).refuse(name)
    }

    /** [checkField]'s rules for a value held as the octets at `[from, to)` of [octets]: well-formed UTF-8 as well, since it is sent as it is. */
    private fun checkValue(
        name: String,
        octets: ReadBuffer,
        from: Int,
        to: Int,
    ) {
        FieldRules.checkValue(octets, from, to).refuse(name)
        if (!isWellFormedUtf8(octets, from, to)) {
            throw Http3StreamException(
                Http3Violation.Fields.InvalidFieldValue(name, Http3Violation.Fields.FieldValueFault.ForbiddenCharacter),
            )
        }
    }

    // The stream error each shared verdict is in HTTP/3: all H3_MESSAGE_ERROR.
    private fun FieldVerdict.refuse(name: String) {
        when (this) {
            FieldVerdict.Accepted -> Unit
            is FieldVerdict.NotAToken -> throw Http3StreamException(Http3Violation.Fields.InvalidFieldName(name))
            is FieldVerdict.NotLowerCase -> throw Http3StreamException(Http3Violation.Fields.FieldNameNotLowercase(name))
            is FieldVerdict.ForbiddenOctet ->
                throw Http3StreamException(
                    Http3Violation.Fields.InvalidFieldValue(name, Http3Violation.Fields.FieldValueFault.ForbiddenCharacter),
                )
            is FieldVerdict.EdgeSpace ->
                throw Http3StreamException(
                    Http3Violation.Fields.InvalidFieldValue(name, Http3Violation.Fields.FieldValueFault.EdgeWhitespace),
                )
            FieldVerdict.ConnectionSpecific -> throw Http3StreamException(Http3Violation.Fields.ConnectionSpecificField(name))
        }
    }

    // The stream error each shared pseudo-header verdict is in HTTP/3.
    private fun refuse(verdict: PseudoVerdict) {
        if (verdict is PseudoVerdict.Refused) refuse(verdict, verdict.pseudo.text)
    }

    private fun refuse(
        verdict: PseudoVerdict,
        name: String,
    ) {
        when (verdict) {
            PseudoVerdict.Accepted -> Unit
            is PseudoVerdict.Unexpected -> throw Http3StreamException(Http3Violation.PseudoHeaders.UnexpectedPseudoHeader(name))
            is PseudoVerdict.AfterRegularField -> throw Http3StreamException(
                Http3Violation.PseudoHeaders.PseudoHeaderAfterRegularField(name),
            )
            is PseudoVerdict.Duplicate -> throw Http3StreamException(Http3Violation.PseudoHeaders.DuplicatePseudoHeader(name))
            is PseudoVerdict.Missing -> throw Http3StreamException(Http3Violation.PseudoHeaders.MissingPseudoHeader(name))
            is PseudoVerdict.Empty -> throw Http3StreamException(Http3Violation.PseudoHeaders.EmptyPseudoHeader(name))
        }
    }

    /** A response's field section (a final one, [status] its `:status`) answering a request made with [requestMethod]. */
    fun response(
        section: ReceivedSection,
        status: Int,
        requestMethod: String,
    ): BodyBound = section.releasingOnFailure { responseBound(scan(section, MessageShape.Response), status, requestMethod) }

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

    /** A response's `:status` (§4.3.2): three digits, 100..599. Missing, or not that, is a stream error. */
    fun status(section: ReceivedSection): Int {
        val raw =
            section.pseudoValue(":status", { it }, { throw Http3StreamException(Http3Violation.PseudoHeaders.StatusPseudoHeaderMissing) })
        return PseudoRules.statusCode(raw).fold(
            parsed = { it.code },
            malformed = { throw Http3StreamException(Http3Violation.PseudoHeaders.StatusNotNumeric(raw)) },
        )
    }

    /** A trailer section: regular fields only, so no pseudo-header at all (§4.3). A section it refuses is released. */
    fun trailers(section: ReceivedSection) {
        section.releasingOnFailure { scan(section, MessageShape.Trailers) }
    }

    /** The `content-length` a scan found: none, or its value. */
    private class Length(
        val declared: CoreBodyBound,
    ) {
        fun bound(): BodyBound =
            declared.fold(
                none = { BodyBound.Unbounded },
                exactly = { count -> BodyBound.Exactly(declared, count) },
                invalid = { BodyBound.Unbounded },
            )
    }

    /** One pass over [section]: every field's name and value held to the rules, and the `content-length` it declares. */
    private fun scan(
        section: ReceivedSection,
        shape: MessageShape,
    ): Length {
        var seen = PseudoSeen.None
        val pseudo = section.pseudo
        for (i in pseudo.indices) {
            val name = pseudo[i].name
            checkField(name, pseudo[i].value)
            val which = PseudoRules.pseudoOf(name)
            refuse(PseudoRules.admit(shape, which, seen, section.order.isLate(i)), name)
            seen += which
        }
        var declared = CoreBodyBound.None
        val fields = section.fields
        for (i in 0 until fields.size) {
            val name = fields.name(i).text
            checkName(name)
            val id = FieldNames.idOf(fields.name(i))
            fields.valueOctets(i) { octets, from, to ->
                checkValue(name, octets, from, to)
                FieldRules.checkConnectionSpecific(id, octets, from, to).refuse(name)
                if (id == CONTENT_LENGTH) {
                    declared = declared.declare(octets, from, to)
                    if (declared.isInvalid) {
                        throw Http3StreamException(
                            Http3Violation.Message.InvalidContentLength(textOf(octets, from, to)),
                        )
                    }
                }
            }
        }
        return Length(declared)
    }

    private val TE = FieldNames.idOf(FieldNames.Te)
    private const val TRAILERS = "trailers"
    private val CONTENT_LENGTH = FieldNames.idOf(FieldNames.ContentLength)

    private fun textOf(
        octets: ReadBuffer,
        from: Int,
        to: Int,
    ): String {
        val text = StringBuilder(to - from)
        for (i in from until to) text.append((octets[i].toInt() and 0xFF).toChar())
        return text.toString()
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
    if (size > limit) throw Http3StreamException(Http3Violation.Fields.FieldSectionExceedsPeerLimit(size.bytes, limit.bytes))
}

internal fun checkFieldSectionSendable(
    fields: List<QpackHeaderField>,
    limit: Long,
) {
    if (limit == Long.MAX_VALUE) return
    var size = 0L
    for (field in fields) size += qpackEntrySize(field.name, field.value)
    if (size > limit) throw Http3StreamException(Http3Violation.Fields.FieldSectionExceedsPeerLimit(size.bytes, limit.bytes))
}
