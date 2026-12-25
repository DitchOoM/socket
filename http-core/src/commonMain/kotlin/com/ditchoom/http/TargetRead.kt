package com.ditchoom.http

import com.ditchoom.address.InternalAddressApi
import com.ditchoom.address.readAuthority
import com.ditchoom.buffer.ReadBuffer
import kotlin.jvm.JvmInline

/**
 * A request target as one reading of it found it (RFC 9112 section 3.2): its form, and where the authority it names stands in it. One `Long`
 * and no object; the parts are reachable only through [fold], which makes the caller answer for the target that is valid in no form.
 */
@InternalHttpApi
@ExperimentalHttpApi
@JvmInline
public value class TargetRead
    @PublishedApi
    internal constructor(
        @PublishedApi internal val raw: Long,
    ) {
        /**
         * [read] with the form, as an index of [TargetForm.entries], and the `[start, end)` of the authority, counted from the target's first
         * octet: both 0 when the target names none (the origin and asterisk forms, and an absolute form whose scheme has none, `urn:x`).
         */
        public inline fun <R> fold(
            read: (form: Int, authorityStart: Int, authorityEnd: Int) -> R,
            invalid: () -> R,
        ): R =
            if (raw < 0) {
                invalid()
            } else {
                read((raw ushr FORM_SHIFT).toInt(), (raw ushr OFFSET_BITS).toInt() and OFFSET_MASK, raw.toInt() and OFFSET_MASK)
            }

        public companion object {
            // A target is far under 2^30 octets: its head is bounded well before.
            @PublishedApi internal const val OFFSET_BITS: Int = 30

            @PublishedApi internal const val FORM_SHIFT: Int = 60

            @PublishedApi internal const val OFFSET_MASK: Int = (1 shl OFFSET_BITS) - 1

            internal val Invalid = TargetRead(-1)

            internal fun of(
                form: TargetForm,
                start: Int,
                end: Int,
            ): TargetRead = TargetRead((form.ordinal.toLong() shl FORM_SHIFT) or (start.toLong() shl OFFSET_BITS) or end.toLong())

            /** The target at `[from, to)` of [buffer] with [method]. Assumes every octet already passed [isTargetOctet]. */
            public fun of(
                method: Method,
                buffer: ReadBuffer,
                from: Int,
                to: Int,
            ): TargetRead = readTarget(method, to - from) { buffer[from + it].toInt() and 0xFF }
        }
    }

// The one reading of a target: CONNECT asks for `host:port`, `*` is OPTIONS only, a leading `/` is the origin form, anything else is an
// absolute URI. An http or https one names a host (RFC 9110 section 4.2.1), and an authority is a host and a port by the rules every host is
// read by, so user information (section 4.2.4) is none.
@OptIn(InternalAddressApi::class)
internal inline fun readTarget(
    method: Method,
    length: Int,
    octet: (Int) -> Int,
): TargetRead {
    if (method == Method.Connect) {
        // authority-form = uri-host ":" port, both given (RFC 9112 section 3.2.3)
        return readAuthority(length, { false }, octet).fold(
            { _, _, port -> if (port == 0) TargetRead.Invalid else TargetRead.of(TargetForm.Authority, 0, length) },
            { TargetRead.Invalid },
        )
    }
    if (length == 1 && octet(0) == '*'.code) {
        return if (method == Method.Options) TargetRead.of(TargetForm.Asterisk, 0, 0) else TargetRead.Invalid
    }
    if (octet(0) == '/'.code) return TargetRead.of(TargetForm.Origin, 0, 0)
    // absolute-URI = scheme ":" hier-part; scheme = ALPHA *( ALPHA / DIGIT / "+" / "-" / "." )
    var colon = 0
    while (colon < length) {
        val c = octet(colon)
        if (c == ':'.code) break
        if (!isAlpha(c) &&
            (colon == 0 || c !in '0'.code..'9'.code && c != '+'.code && c != '-'.code && c != '.'.code)
        ) {
            return TargetRead.Invalid
        }
        colon++
    }
    if (colon == 0 || colon + 1 >= length) return TargetRead.Invalid
    val start = colon + 3
    val named =
        start < length && octet(colon + 1) == '/'.code && octet(colon + 2) == '/'.code && !endsAuthority(octet(start))
    if (!named) {
        val web = AuthorityRules.defaultPort(colon, octet) != SchemePort.None
        return if (web) TargetRead.Invalid else TargetRead.of(TargetForm.Absolute, 0, 0)
    }
    return readAuthority(length - start, ends = { endsAuthority(it) }) { octet(start + it) }.fold(
        { end, _, _ -> TargetRead.of(TargetForm.Absolute, start, start + end) },
        { TargetRead.Invalid },
    )
}

// RFC 3986 section 3.2; a request target holds no `#`.
private fun endsAuthority(c: Int): Boolean = c == '/'.code || c == '?'.code

private fun isAlpha(c: Int): Boolean = c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code

/** An absolute-form target in the parts HTTP/2 and HTTP/3 send: `:scheme`, `:authority` and `:path` (RFC 9113 section 8.3.1). */
@InternalHttpApi
@ExperimentalHttpApi
public class AbsoluteTarget private constructor(
    public val scheme: Scheme,
    public val authority: RequestAuthority,
    public val path: RequestTarget,
) {
    public companion object {
        /**
         * The parts of [target] of a request with [method], which is in the absolute form ([RequestHead.targetForm]). An OPTIONS for a URL
         * with no path and no query asks for the server as a whole, `*` (RFC 9113 section 8.3.1, RFC 9114 section 4.3.1, RFC 9112 section 3.2.4);
         * any other empty path is the root's.
         *
         * @throws InvalidSyntax when it is not.
         */
        public fun of(
            method: Method,
            target: RequestTarget,
        ): AbsoluteTarget {
            val text = target.text
            // Any method but CONNECT and OPTIONS asks for a form the text itself decides.
            return readTarget(Method.Get, text.length) { text[it].code }.fold(
                read = { form, start, end ->
                    if (form != TargetForm.Absolute.ordinal) throw InvalidSyntax(SyntaxKind.RequestTarget, 0)
                    val colon = text.indexOf(':')
                    val scheme = Scheme(text.substring(0, colon).lowercase())
                    if (end == 0) {
                        AbsoluteTarget(scheme, RequestAuthority.Unnamed, RequestTarget(text.substring(colon + 1)))
                    } else {
                        // RFC 3986 section 6.2.3: an empty path is the root's.
                        val rest = text.substring(end)
                        val path =
                            RequestTarget(
                                when {
                                    rest.startsWith('/') -> rest
                                    rest.isEmpty() && method == Method.Options -> "*"
                                    else -> "/$rest"
                                },
                            )
                        AbsoluteTarget(scheme, RequestAuthority.of(text.substring(start, end)), path)
                    }
                },
                invalid = { throw InvalidSyntax(SyntaxKind.RequestTarget, 0) },
            )
        }
    }
}
