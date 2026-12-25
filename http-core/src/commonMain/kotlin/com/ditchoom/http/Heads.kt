package com.ditchoom.http

import com.ditchoom.sansio.Fields
import kotlin.jvm.JvmInline

/**
 * The target of a request as sent on the request line (RFC 9112 §3.2): visible ASCII without whitespace. Its form is
 * fixed by the method beside it, see [TargetForm.of].
 *
 * @throws InvalidSyntax when [text] is empty or holds an octet a URI may not.
 */
@ExperimentalHttpApi
@JvmInline
public value class RequestTarget(
    public val text: String,
) {
    init {
        val bad = firstNonTargetOctet(text)
        if (bad >= 0) throw InvalidSyntax(SyntaxKind.RequestTarget, bad)
    }

    override fun toString(): String = text

    public companion object {
        /** `/`, the root of the origin. */
        public val Root: RequestTarget = RequestTarget("/")

        /** `*`, the server as a whole (OPTIONS only). */
        public val Asterisk: RequestTarget = RequestTarget("*")
    }
}

/** The four forms of a request target (RFC 9112 §3.2). Spec-closed. */
@ExperimentalHttpApi
public enum class TargetForm {
    /** `/path?query`: a request to an origin server. */
    Origin,

    /** `scheme://authority/path?query`: a request to a proxy. */
    Absolute,

    /** `host:port`: CONNECT only. */
    Authority,

    /** `*`: OPTIONS only. */
    Asterisk,
    ;

    public companion object {
        /**
         * The form [target] takes with [method]: CONNECT asks for `host:port`; `*` is OPTIONS only; a leading `/` is the
         * origin form; anything else must be an absolute URI, whose authority, which an `http` or `https` one has, is a host and a port with
         * no user information (RFC 9110 section 4.2).
         *
         * @throws InvalidSyntax when [target] is not valid in that form.
         */
        public fun of(
            method: Method,
            target: RequestTarget,
        ): TargetForm {
            val text = target.text
            return readTarget(method, text.length) { text[it].code }.fold(
                read = { form, _, _ -> entries[form] },
                invalid = { throw InvalidSyntax(SyntaxKind.RequestTarget, 0) },
            )
        }
    }
}

private fun isHex(c: Int): Boolean = c in '0'.code..'9'.code || c in 'a'.code..'f'.code || c in 'A'.code..'F'.code

/**
 * Whether [c] may appear in a request target: the URI octets of RFC 3986 (unreserved, reserved but `#`, and `%`).
 * Whitespace, controls, non-ASCII and `"<>\^`{|}#` may not.
 */
@InternalHttpApi
@ExperimentalHttpApi
public fun isTargetOctet(c: Int): Boolean =
    c in 0x21..0x7E &&
        c != '"'.code &&
        c != '<'.code &&
        c != '>'.code &&
        c != '\\'.code &&
        c != '^'.code &&
        c != '`'.code &&
        c != '{'.code &&
        c != '|'.code &&
        c != '}'.code &&
        c != '#'.code

/** The index of the first octet of [text] a request target may not hold, or -1. */
internal fun firstNonTargetOctet(text: String): Int {
    if (text.isEmpty()) return 0
    for (i in text.indices) {
        val c = text[i].code
        if (!isTargetOctet(c)) return i
        if (c == '%'.code && (i + 2 >= text.length || !isHex(text[i + 1].code) || !isHex(text[i + 2].code))) return i
    }
    return -1
}

/**
 * A request head: what every HTTP version carries before the content. Immutable; [fields] is whatever [Fields] the
 * caller gave (a [FieldList] when this side built it). Change one part with a `with…` function.
 */
@ExperimentalHttpApi
public class RequestHead(
    public val method: Method,
    public val target: RequestTarget,
    public val version: HttpVersion,
    public val fields: Fields,
) {
    /** The form [target] takes with [method]. @throws InvalidSyntax when the pair is not valid. */
    public val targetForm: TargetForm = TargetForm.of(method, target)

    public fun withMethod(method: Method): RequestHead = RequestHead(method, target, version, fields)

    public fun withTarget(target: RequestTarget): RequestHead = RequestHead(method, target, version, fields)

    public fun withVersion(version: HttpVersion): RequestHead = RequestHead(method, target, version, fields)

    public fun withFields(fields: Fields): RequestHead = RequestHead(method, target, version, fields)

    override fun toString(): String = "RequestHead($method $target $version, fields=${fields.size})"
}

/** A response head. Immutable; change one part with a `with…` function. */
@ExperimentalHttpApi
public class ResponseHead(
    public val status: Status,
    public val version: HttpVersion,
    public val fields: Fields,
) {
    public fun withStatus(status: Status): ResponseHead = ResponseHead(status, version, fields)

    public fun withVersion(version: HttpVersion): ResponseHead = ResponseHead(status, version, fields)

    public fun withFields(fields: Fields): ResponseHead = ResponseHead(status, version, fields)

    /**
     * Two heads are equal when they have the same status and version and the same fields in the same order: names without regard
     * to case, values byte for byte. For a test that compares what a client returned with what it expects; not for a hot path
     * (it reads every value as text).
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ResponseHead || status != other.status || version != other.version) return false
        if (fields.size != other.fields.size) return false
        for (i in 0 until fields.size) {
            if (!fields.name(i).text.equals(other.fields.name(i).text, ignoreCase = true)) return false
            if (fields.valueText(i) != other.fields.valueText(i)) return false
        }
        return true
    }

    override fun hashCode(): Int {
        var h = status.hashCode() * 31 + version.hashCode()
        for (i in 0 until fields.size) {
            val name = fields.name(i).text.lowercase()
            h = h * 31 + name.hashCode()
        }
        return h
    }

    override fun toString(): String = "ResponseHead($version $status, fields=${fields.size})"
}
