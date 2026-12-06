package com.ditchoom.http.client

/**
 * Percent-encoding into a request target (RFC 3986 §2.1), straight into [out] with no intermediate string: UTF-8 octets
 * of each code point, a lone surrogate as U+FFFD. [keep] says which ASCII octets stay as they are.
 */
internal inline fun percentEncode(
    value: CharSequence,
    out: StringBuilder,
    keep: (Int) -> Boolean,
) {
    var i = 0
    val n = value.length
    while (i < n) {
        val c = value[i].code
        if (c < 0x80) {
            if (keep(c)) out.append(c.toChar()) else escape(out, c)
            i++
            continue
        }
        var cp = c
        if (c in 0xD800..0xDBFF && i + 1 < n && value[i + 1].code in 0xDC00..0xDFFF) {
            cp = 0x10000 + ((c - 0xD800) shl 10) + (value[i + 1].code - 0xDC00)
            i++
        } else if (c in 0xD800..0xDFFF) {
            cp = 0xFFFD
        }
        i++
        when {
            cp < 0x800 -> {
                escape(out, 0xC0 or (cp shr 6))
                escape(out, 0x80 or (cp and 0x3F))
            }
            cp < 0x10000 -> {
                escape(out, 0xE0 or (cp shr 12))
                escape(out, 0x80 or ((cp shr 6) and 0x3F))
                escape(out, 0x80 or (cp and 0x3F))
            }
            else -> {
                escape(out, 0xF0 or (cp shr 18))
                escape(out, 0x80 or ((cp shr 12) and 0x3F))
                escape(out, 0x80 or ((cp shr 6) and 0x3F))
                escape(out, 0x80 or (cp and 0x3F))
            }
        }
    }
}

private const val HEX = "0123456789ABCDEF"

@PublishedApi
internal fun escape(
    out: StringBuilder,
    octet: Int,
) {
    out.append('%')
    out.append(HEX[octet shr 4])
    out.append(HEX[octet and 0xF])
}

/** RFC 3986 unreserved: ALPHA DIGIT `-` `.` `_` `~`. */
internal fun isUnreserved(c: Int): Boolean =
    c in 'a'.code..'z'.code ||
        c in 'A'.code..'Z'.code ||
        c in '0'.code..'9'.code ||
        c == '-'.code ||
        c == '.'.code ||
        c == '_'.code ||
        c == '~'.code

/** Kept in one path segment (pchar less `/`): unreserved, sub-delims, `:` and `@`. */
internal fun keptInSegment(c: Int): Boolean =
    isUnreserved(c) ||
        c == '!'.code ||
        c == '$'.code ||
        c == '&'.code ||
        c == '\''.code ||
        c == '('.code ||
        c == ')'.code ||
        c == '*'.code ||
        c == '+'.code ||
        c == ','.code ||
        c == ';'.code ||
        c == '='.code ||
        c == ':'.code ||
        c == '@'.code

/** Kept in a query name or value: what a segment keeps, less the `&` `=` `+` that delimit form pairs, plus `/` and `?`. */
internal fun keptInQuery(c: Int): Boolean =
    (keptInSegment(c) && c != '&'.code && c != '='.code && c != '+'.code) || c == '/'.code || c == '?'.code

/** Kept in a raw path (already encoded): a segment's octets, `/` and `%`. */
internal fun keptInRawPath(c: Int): Boolean = keptInSegment(c) || c == '/'.code || c == '%'.code
