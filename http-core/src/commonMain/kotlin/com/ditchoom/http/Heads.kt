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
         * origin form; anything else must be an absolute URI.
         *
         * @throws InvalidSyntax when [target] is not valid in that form.
         */
        public fun of(
            method: Method,
            target: RequestTarget,
        ): TargetForm {
            val text = target.text
            val form = formOf(method, text.length) { text[it].code }
            if (form < 0) throw InvalidSyntax(SyntaxKind.RequestTarget, 0)
            return entries[form]
        }
    }
}

/**
 * The form of a target read through [octet] over `0 until length`, as an index of [TargetForm.entries], or -1 when it is
 * not valid with that method. Assumes every octet already passed [isTargetOctet].
 */
@InternalHttpApi
@ExperimentalHttpApi
public inline fun formOf(
    method: Method,
    length: Int,
    octet: (Int) -> Int,
): Int {
    if (method == Method.Connect) return if (authority(length, PORT_REQUIRED, octet)) 2 else -1
    if (length == 1 && octet(0) == '*'.code) return if (method == Method.Options) 3 else -1
    if (octet(0) == '/'.code) return 0
    // absolute-URI = scheme ":" hier-part; scheme = ALPHA *( ALPHA / DIGIT / "+" / "-" / "." )
    if (!isAlpha(octet(0))) return -1
    for (i in 1 until length) {
        val c = octet(i)
        if (c == ':'.code) return if (i + 1 < length) 1 else -1
        if (!isAlpha(c) && c !in '0'.code..'9'.code && c != '+'.code && c != '-'.code && c != '.'.code) return -1
    }
    return -1
}

/** Whether the octets are a Host field value: `uri-host [":" port]` with no userinfo, or empty (RFC 9110 §7.2). */
@InternalHttpApi
@ExperimentalHttpApi
public inline fun isHostValue(
    length: Int,
    octet: (Int) -> Int,
): Boolean = length == 0 || authority(length, PORT_OPTIONAL, octet)

@PublishedApi internal const val PORT_REQUIRED: Int = 1

@PublishedApi internal const val PORT_OPTIONAL: Int = 0

// uri-host [":" port] (RFC 3986 §3.2.2), no userinfo; PORT_REQUIRED for the CONNECT target, which needs host and port.
@PublishedApi
internal inline fun authority(
    length: Int,
    port: Int,
    octet: (Int) -> Int,
): Boolean {
    val requirePort = port == PORT_REQUIRED
    var hostEnd = length
    if (length > 0 && octet(0) == '['.code) {
        var close = -1
        for (i in 1 until length) {
            val c = octet(i)
            if (c == ']'.code) {
                close = i
                break
            }
            if (!isHex(c) && c != ':'.code && c != '.'.code) return false
        }
        if (close < 2) return false
        hostEnd = close + 1
        if (hostEnd < length && octet(hostEnd) != ':'.code) return false
    } else {
        for (i in 0 until length) {
            val c = octet(i)
            if (c == ':'.code) {
                hostEnd = i
                break
            }
            if (!isRegNameOctet(c)) return false
        }
    }
    if (hostEnd == length) return !requirePort
    if (requirePort && hostEnd == 0) return false
    if (hostEnd + 1 == length) return !requirePort
    for (i in hostEnd + 1 until length) if (octet(i) !in '0'.code..'9'.code) return false
    return true
}

@PublishedApi
internal fun isAlpha(c: Int): Boolean = c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code

@PublishedApi
internal fun isHex(c: Int): Boolean = c in '0'.code..'9'.code || c in 'a'.code..'f'.code || c in 'A'.code..'F'.code

// reg-name = *( unreserved / pct-encoded / sub-delims ); the % is checked as an octet only.
@PublishedApi
internal fun isRegNameOctet(c: Int): Boolean =
    isAlpha(c) ||
        c in '0'.code..'9'.code ||
        c == '-'.code ||
        c == '.'.code ||
        c == '_'.code ||
        c == '~'.code ||
        c == '%'.code ||
        c == '!'.code ||
        c == '$'.code ||
        c in '&'.code..','.code ||
        c == ';'.code ||
        c == '='.code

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
