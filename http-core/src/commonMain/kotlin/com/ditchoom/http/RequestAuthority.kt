package com.ditchoom.http

import com.ditchoom.address.InternalAddressApi
import com.ditchoom.address.readAuthority
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.sansio.Fields

/**
 * The one authority a request a server read is for. A request can say it in two places, and the connection settles which one counts before
 * anything is handed up, so a check and a route that both ask here see the same host:
 *
 *  - HTTP/1.1: the authority of an absolute-form target, or of a CONNECT's, whatever Host says (RFC 9112 section 3.2.2); else Host;
 *  - HTTP/2 and HTTP/3: `:authority`, else Host (RFC 9113 section 8.3.1, RFC 9114 section 4.3.1).
 *
 * A request with two Host fields, and one of HTTP/2 or HTTP/3 whose Host names another host or port than its `:authority`, never reaches a
 * handler. The Host field stays readable among the fields as it was sent.
 */
@ExperimentalHttpApi
public sealed interface RequestAuthority {
    /** The request is for [authority], as it was sent. */
    public class Named(
        public val authority: Authority,
    ) : RequestAuthority {
        override fun equals(other: Any?): Boolean = other is Named && other.authority == authority

        override fun hashCode(): Int = authority.hashCode()

        override fun toString(): String = authority.text
    }

    /**
     * The request names none: an HTTP/1.0 request without Host, an empty Host, an HTTP/2 request with neither place, or a target whose
     * scheme has no authority (`urn:x`).
     */
    public object Unnamed : RequestAuthority {
        override fun toString(): String = "RequestAuthority.Unnamed"
    }

    public companion object {
        /** The authority at `[from, to)` of [buffer], which [AuthorityRules.isAuthority] accepted, or [Unnamed] when that is empty; as [of] makes it. */
        @InternalHttpApi
        public fun of(
            buffer: ReadBuffer,
            from: Int,
            to: Int,
        ): RequestAuthority = if (from == to) Unnamed else of(latin1Of(buffer, from, to))

        /**
         * The authority [text], held to the rules of [Authority]. A colon with no port behind it (`example.com:`) names no port (RFC 3986
         * section 3.2.3) and is not handed up: the authority has none.
         *
         * @throws InvalidSyntax when [text] is no authority.
         */
        @InternalHttpApi
        public fun of(text: String): Named {
            val authority = Authority(text)
            return Named(if (text.endsWith(':')) Authority(text.dropLast(1)) else authority)
        }

        /** The authority of a request whose one Host among [fields] is it, or [Unnamed] when there is none. */
        @InternalHttpApi
        public fun ofHost(fields: Fields): RequestAuthority =
            fields.first(
                FieldNames.Host,
                { at -> fields.valueBytes(at) { octets, from, to -> of(octets, from, to) } },
                { Unnamed },
            )
    }
}

/** How every version reads the places a request names its authority in: in place, and nothing is allocated. */
@OptIn(InternalAddressApi::class)
@InternalHttpApi
@ExperimentalHttpApi
public object AuthorityRules {
    /**
     * The one Host field among [fields]: [one] with its index, [none] when no field is named Host, or [second] when more than one is, which no
     * version allows (RFC 9112 section 3.2, RFC 9113 section 8.3.1). Nothing is allocated.
     */
    public inline fun <R> withHost(
        fields: NamedFields,
        none: () -> R,
        second: () -> R,
        one: (index: Int) -> R,
    ): R {
        var at = -1
        for (i in 0 until fields.size) {
            if (!fields.nameIs(i, FieldNames.Host)) continue
            if (at >= 0) return second()
            at = i
        }
        return if (at < 0) none() else one(at)
    }

    /**
     * Whether the octets of [buffer] at `[from, to)` are `uri-host [":" port]` with no user information (RFC 9110 section 7.2) that names a
     * host: empty is none (a port alone, `:8080`, is already no host to the reading of a host). Every version of this library's server refuses
     * a request whose host is empty (RFC 9112 section 3.2 would allow an empty Host on `OPTIONS *`, and it is refused there too), so no caller asks "or empty".
     */
    public fun isAuthority(
        buffer: ReadBuffer,
        from: Int,
        to: Int,
    ): Boolean =
        from < to &&
            readAuthority(to - from, ends = { false }) { buffer[from + it].toInt() and 0xFF }.fold({ _, _, _ -> true }, { false })

    /**
     * Holds the Host fields of a request about to be sent to what a server of this library reads.
     *
     * @throws InvalidSyntax when a Host value is not an [Authority] that names a host (an empty one is refused by every server of this library), or when there is a second Host (its offset is the field's index).
     */
    public fun checkSent(fields: Fields) {
        var hosts = 0
        for (i in 0 until fields.size) {
            if (!fields.nameIs(i, FieldNames.Host)) continue
            if (hosts++ > 0) throw InvalidSyntax(SyntaxKind.FieldName, i)
            if (!fields.valueBytes(i) { octets, from, to -> isAuthority(octets, from, to) }) throw InvalidSyntax(SyntaxKind.FieldValue, 0)
        }
    }

    /** The port an authority with none stands for in a request of the scheme at `[from, to)` of [buffer]. */
    public fun defaultPort(
        buffer: ReadBuffer,
        from: Int,
        to: Int,
    ): SchemePort = defaultPort(to - from) { buffer[from + it].toInt() and 0xFF }

    /** As the other [defaultPort], for the scheme [text]. */
    public fun defaultPort(text: String): SchemePort = defaultPort(text.length) { text[it].code }

    /**
     * [checkSent] of the fields of [head], and: a request whose target is a URL names its authority there, so its Host (when it has one) names
     * the same host and port (RFC 9112 section 3.2.2, RFC 9110 section 7.2); a request that names two is one a proxy and a server read
     * differently.
     *
     * @throws InvalidSyntax as [checkSent] does, or [SyntaxKind.FieldValue] at the Host field's index when it names another authority than the target.
     */
    public fun checkSent(head: RequestHead) {
        checkSent(head.fields)
        if (head.targetForm != TargetForm.Absolute) return
        val parts = AbsoluteTarget.of(head.method, head.target)
        val authority =
            when (val named = parts.authority) {
                is RequestAuthority.Named -> named
                RequestAuthority.Unnamed -> return
            }
        val port = defaultPort(parts.scheme.text)
        val fields = head.fields
        for (i in 0 until fields.size) {
            if (!fields.nameIs(i, FieldNames.Host)) continue
            val same = fields.valueBytes(i) { octets, from, to -> agree(authority.authority.text, octets, from, to, port) }
            if (!same) throw InvalidSyntax(SyntaxKind.FieldValue, i)
        }
    }

    /**
     * Whether the authorities at `[from, to)` of [buffer] and `[otherFrom, otherTo)` of [other] name the same host and port (RFC 9113 section
     * 8.3.1, RFC 3986 section 6.2): letters are compared without case, and an absent port is [defaultPort].
     */
    public fun agree(
        buffer: ReadBuffer,
        from: Int,
        to: Int,
        other: ReadBuffer,
        otherFrom: Int,
        otherTo: Int,
        defaultPort: SchemePort,
    ): Boolean =
        agree(
            to - from,
            { buffer[from + it].toInt() and 0xFF },
            otherTo - otherFrom,
            { other[otherFrom + it].toInt() and 0xFF },
            defaultPort,
        )

    /** As the other [agree], for an authority held as [text]. */
    public fun agree(
        text: String,
        other: ReadBuffer,
        otherFrom: Int,
        otherTo: Int,
        defaultPort: SchemePort,
    ): Boolean = agree(text.length, { text[it].code }, otherTo - otherFrom, { other[otherFrom + it].toInt() and 0xFF }, defaultPort)

    private inline fun agree(
        length: Int,
        octet: (Int) -> Int,
        otherLength: Int,
        otherOctet: (Int) -> Int,
        defaultPort: SchemePort,
    ): Boolean {
        var hostEnd = 0
        var port = defaultPort.number
        readAuthority(length, { false }, octet).fold(
            { _, end, given ->
                hostEnd = end
                if (given != 0) port = given
            },
            { return false },
        )
        var otherPort = defaultPort.number
        readAuthority(otherLength, { false }, otherOctet).fold(
            { _, end, given ->
                if (end != hostEnd) return false
                if (given != 0) otherPort = given
            },
            { return false },
        )
        if (port != otherPort) return false
        for (i in 0 until hostEnd) if (Syntax.lower(octet(i)) != Syntax.lower(otherOctet(i))) return false
        return true
    }

    internal inline fun defaultPort(
        length: Int,
        octet: (Int) -> Int,
    ): SchemePort {
        if (length != HTTP.length && length != HTTPS.length) return SchemePort.None
        for (i in 0 until length) if (Syntax.lower(octet(i)) != HTTPS[i].code) return SchemePort.None
        return if (length == HTTP.length) SchemePort.Http else SchemePort.Https
    }

    private const val HTTP = "http"
    private const val HTTPS = "https"
}

/** The scheme of a request, as far as the port of an authority that names none goes (RFC 3986 section 6.2.3). */
@InternalHttpApi
@ExperimentalHttpApi
public enum class SchemePort(
    internal val number: Int,
) {
    /** `http`: port 80. */
    Http(80),

    /** `https`: port 443. */
    Https(443),

    /** Any other scheme: an authority without a port has none. */
    None(0),
}
