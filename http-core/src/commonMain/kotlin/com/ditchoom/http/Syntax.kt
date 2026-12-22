package com.ditchoom.http

import com.ditchoom.buffer.ReadBuffer

/**
 * The octet classes of RFC 9110 §5.6: `tchar` for tokens, the field-value octets and the quoted-string octets. Each class
 * is a 256-bit table in four longs, so a test is a shift and a mask, with no allocation and no branch per class member.
 */
@InternalHttpApi
@ExperimentalHttpApi
public object Syntax {
    // tchar = "!" / "#" / "$" / "%" / "&" / "'" / "*" / "+" / "-" / "." / "^" / "_" / "`" / "|" / "~" / DIGIT / ALPHA
    private const val TCHAR_0: Long = 0x03FF_6CFA_0000_0000L
    private const val TCHAR_1: Long = 0x57FF_FFFF_C7FF_FFFEL

    /** Whether [octet] (0–255) is a `tchar`. */
    public fun isTchar(octet: Int): Boolean =
        when (octet ushr 6) {
            0 -> (TCHAR_0 ushr octet) and 1L != 0L
            1 -> (TCHAR_1 ushr (octet - 64)) and 1L != 0L
            else -> false
        }

    /**
     * Whether [octet] may appear inside a field value: HTAB, SP, VCHAR or obs-text. CR, LF, NUL, every other control and
     * DEL may not (RFC 9110 §5.5).
     */
    public fun isFieldValueOctet(octet: Int): Boolean = octet == HTAB || (octet in SP..0xFF && octet != DEL)

    /** Whether [octet] is `qdtext` inside a quoted-string: HTAB, SP, `!`, `#`–`[`, `]`–`~` or obs-text. */
    public fun isQdtext(octet: Int): Boolean =
        octet == HTAB || octet == SP || octet == 0x21 || octet in 0x23..0x5B || octet in 0x5D..0x7E || octet in 0x80..0xFF

    /** Whether [text] is a non-empty token. */
    public fun isToken(text: CharSequence): Boolean {
        if (text.isEmpty()) return false
        for (c in text) if (!isTchar(c.code)) return false
        return true
    }

    /** Whether the octets of [buffer] in `[from, to)` are a non-empty token. Reads by index; the position is not moved. */
    public fun isToken(
        buffer: ReadBuffer,
        from: Int,
        to: Int,
    ): Boolean {
        if (from >= to) return false
        for (i in from until to) if (!isTchar(buffer[i].toInt() and 0xFF)) return false
        return true
    }

    /** ASCII lower case of [octet]; other octets unchanged. */
    public fun lower(octet: Int): Int = if (octet in 0x41..0x5A) octet or 0x20 else octet

    @PublishedApi internal const val HTAB: Int = 0x09

    @PublishedApi internal const val SP: Int = 0x20
    internal const val DEL: Int = 0x7F
    internal const val CR: Int = 0x0D
    internal const val LF: Int = 0x0A
}

/** A text was asked to be a [kind] and is not, first at [offset]. */
@ExperimentalHttpApi
public class InvalidSyntax(
    public val kind: SyntaxKind,
    public val offset: Int,
) : IllegalArgumentException() {
    override fun toString(): String = "InvalidSyntax($kind, offset=$offset)"
}

/** What a piece of text had to be. */
@ExperimentalHttpApi
public enum class SyntaxKind {
    /** A method: a token (RFC 9110 §9.1). */
    Method,

    /** A field name: a token (RFC 9110 §5.1). */
    FieldName,

    /** A field value: HTAB, SP and visible ASCII, without leading or trailing whitespace (RFC 9110 §5.5). */
    FieldValue,

    /** A request target: visible ASCII, no whitespace (RFC 9112 §3.2). */
    RequestTarget,

    /** A content coding: a token (RFC 9110 §8.4.1). */
    ContentCoding,

    /** A URI scheme: a letter, then letters, digits, `+`, `-` or `.` (RFC 3986 §3.1). */
    Scheme,

    /** A protocol name: a token, optionally `/` and a token (RFC 9110 §7.8). */
    Protocol,
}
