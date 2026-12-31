package com.ditchoom.http

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields

/**
 * What a rule of [FieldRules] found. [Accepted] is one object, so the answer to a field that passes allocates nothing; a
 * [Refused] one is made only for a field that failed. The version that asked maps it to the failure its wire calls for
 * (an exception, a stream error, a stream reset): the rule is the same in every version, the consequence is not.
 */
@InternalHttpApi
public sealed interface FieldVerdict {
    /** The field passed the rule. */
    public object Accepted : FieldVerdict

    /** The field broke a rule. */
    public sealed interface Refused : FieldVerdict

    /** A name that is empty or has a character that is not a `tchar` (RFC 9110 §5.1, §5.6.2), first at [at]. */
    public class NotAToken(
        public val at: Int,
    ) : Refused {
        override fun toString(): String = "NotAToken(at=$at)"
    }

    /** A name with an upper-case letter at [at], where the version sends lower case only (RFC 9113 §8.2.1, RFC 9114 §4.2). */
    public class NotLowerCase(
        public val at: Int,
    ) : Refused {
        override fun toString(): String = "NotLowerCase(at=$at)"
    }

    /** A value octet at [at] outside HTAB, SP, VCHAR and obs-text: NUL, CR, LF, another control or DEL (RFC 9110 §5.5). */
    public class ForbiddenOctet(
        public val at: Int,
    ) : Refused {
        override fun toString(): String = "ForbiddenOctet(at=$at)"
    }

    /** A value with SP or HTAB at its start or end, at [at] (RFC 9110 §5.5). */
    public class EdgeSpace(
        public val at: Int,
    ) : Refused {
        override fun toString(): String = "EdgeSpace(at=$at)"
    }

    /**
     * A field that names the connection and not the message: Connection, Keep-Alive, Proxy-Connection, Transfer-Encoding,
     * Upgrade, or a TE other than `trailers`. HTTP/2 and HTTP/3 carry none (RFC 9113 §8.2.2, RFC 9114 §4.2); HTTP/1.1 may
     * (RFC 9110 §7.6.1), so its callers never ask.
     */
    public object ConnectionSpecific : Refused
}

/** The case a version's field names are in on the wire. */
@InternalHttpApi
public enum class NameCase {
    /** HTTP/1.1: names compare without case (RFC 9110 §5.1). */
    Any,

    /** HTTP/2 and HTTP/3: an upper-case letter makes the message malformed (RFC 9113 §8.2.1, RFC 9114 §4.2). */
    Lower,
}

/**
 * The field grammar and the connection-specific field list, once for HTTP/1, HTTP/2 and HTTP/3. Nothing here throws or
 * allocates for a field that passes. A pseudo-header's name is checked with its leading `:` left out (pass `from = 1`).
 */
@InternalHttpApi
public object FieldRules {
    // The ids are looked up once; a field's id is the key HPACK's decoder and a parser already hold.
    private val CONNECTION = FieldNames.idOf(FieldNames.Connection)
    private val KEEP_ALIVE = FieldNames.idOf(FieldNames.KeepAlive)
    private val PROXY_CONNECTION = FieldNames.idOf(FieldNames.ProxyConnection)
    private val TRANSFER_ENCODING = FieldNames.idOf(FieldNames.TransferEncoding)
    private val UPGRADE = FieldNames.idOf(FieldNames.Upgrade)
    private val TE = FieldNames.idOf(FieldNames.Te)

    /** [name] from [from] on is a token, in the [case] the version sends. */
    public fun checkName(
        name: CharSequence,
        case: NameCase,
        from: Int = 0,
    ): FieldVerdict = nameVerdict(name.length - from, case) { name[from + it].code }

    /** The octets of [buffer] at `[from, to)` are a token, in the [case] the version sends. The position is not moved. */
    public fun checkName(
        buffer: ReadBuffer,
        from: Int,
        to: Int,
        case: NameCase,
    ): FieldVerdict = nameVerdict(to - from, case) { buffer[from + it].toInt() and 0xFF }

    /** The text [value] is a field value in ASCII: a char from U+0080 is not an octet and is [ForbiddenOctet][FieldVerdict.ForbiddenOctet]. */
    public fun checkValue(value: CharSequence): FieldVerdict =
        valueVerdict(value.length) {
            if (value[it].code <
                0x80
            ) {
                value[it].code
            } else {
                -1
            }
        }

    /**
     * The decoded text [value] of a field whose octets are UTF-8 is a field value: a char from U+0080 is obs-text and
     * passes, the rest is held to [checkValue]'s rules.
     */
    public fun checkDecodedValue(value: CharSequence): FieldVerdict = valueVerdict(value.length) { value[it].code.coerceAtMost(0xFF) }

    /** The octets of [buffer] at `[from, to)` are a field value. The position is not moved. */
    public fun checkValue(
        buffer: ReadBuffer,
        from: Int,
        to: Int,
    ): FieldVerdict = valueVerdict(to - from) { buffer[from + it].toInt() and 0xFF }

    /** Whether the well-known field [id] ([FieldNames.idOf]) is one of the five connection-specific names. TE is not: see [checkConnectionSpecific]. */
    public fun isConnectionSpecificName(id: Int): Boolean =
        id >= 0 && (id == CONNECTION || id == KEEP_ALIVE || id == PROXY_CONNECTION || id == TRANSFER_ENCODING || id == UPGRADE)

    /** Whether [name] is one of the five connection-specific names. */
    public fun isConnectionSpecificName(name: FieldName): Boolean = isConnectionSpecificName(FieldNames.idOf(name))

    /**
     * [ConnectionSpecific][FieldVerdict.ConnectionSpecific] for the field with well-known [id] and the value at
     * `[from, to)` of [buffer] when it is one of the five names, or TE with a value other than `trailers`; else
     * [Accepted][FieldVerdict.Accepted].
     */
    public fun checkConnectionSpecific(
        id: Int,
        buffer: ReadBuffer,
        from: Int,
        to: Int,
    ): FieldVerdict =
        when {
            isConnectionSpecificName(id) -> FieldVerdict.ConnectionSpecific
            id >= 0 && id == TE && !isTrailers(buffer, from, to) -> FieldVerdict.ConnectionSpecific
            else -> FieldVerdict.Accepted
        }

    /** [checkConnectionSpecific] of field [index] of [fields]. */
    public fun checkConnectionSpecific(
        fields: Fields,
        index: Int,
    ): FieldVerdict {
        val id = FieldNames.idOf(fields.name(index))
        if (id < 0) return FieldVerdict.Accepted
        if (id != TE) return if (isConnectionSpecificName(id)) FieldVerdict.ConnectionSpecific else FieldVerdict.Accepted
        return fields.valueBytes(index) { buffer, from, to -> checkConnectionSpecific(id, buffer, from, to) }
    }

    /** [checkConnectionSpecific] of the field [name] whose value is the text [value]. */
    public fun checkConnectionSpecific(
        name: FieldName,
        value: String,
    ): FieldVerdict {
        val id = FieldNames.idOf(name)
        val specific = if (id >= 0 && id == TE) !isTrailers(value.length) { value[it].code } else isConnectionSpecificName(id)
        return if (specific) FieldVerdict.ConnectionSpecific else FieldVerdict.Accepted
    }

    // A TE value of `trailers`, the one a message may carry (RFC 9113 §8.2.2); compared without case.
    private fun isTrailers(
        buffer: ReadBuffer,
        from: Int,
        to: Int,
    ): Boolean = isTrailers(to - from) { buffer[from + it].toInt() and 0xFF }

    private inline fun isTrailers(
        length: Int,
        at: (Int) -> Int,
    ): Boolean {
        val trailers = "trailers"
        if (length != trailers.length) return false
        for (i in trailers.indices) if (Syntax.lower(at(i)) != trailers[i].code) return false
        return true
    }

    private inline fun nameVerdict(
        length: Int,
        case: NameCase,
        octet: (Int) -> Int,
    ): FieldVerdict {
        if (length <= 0) return FieldVerdict.NotAToken(0)
        for (i in 0 until length) {
            val c = octet(i)
            if (!Syntax.isTchar(c)) return FieldVerdict.NotAToken(i)
            if (case == NameCase.Lower && c in 'A'.code..'Z'.code) return FieldVerdict.NotLowerCase(i)
        }
        return FieldVerdict.Accepted
    }

    // [octet] answers -1 for an element that is not an octet.
    private inline fun valueVerdict(
        length: Int,
        octet: (Int) -> Int,
    ): FieldVerdict {
        for (i in 0 until length) {
            val o = octet(i)
            if (o < 0 || !Syntax.isFieldValueOctet(o)) return FieldVerdict.ForbiddenOctet(i)
            if ((i == 0 || i == length - 1) && (o == Syntax.SP || o == Syntax.HTAB)) return FieldVerdict.EdgeSpace(i)
        }
        return FieldVerdict.Accepted
    }
}

/**
 * Throws what [FieldList.add] throws for a field that broke the grammar: [InvalidSyntax] of name or value, at the offset
 * the verdict names. For the callers that report a bad field to their own caller as that exception.
 */
@InternalHttpApi
public fun FieldVerdict.requireSyntax() {
    when (this) {
        is FieldVerdict.NotAToken -> throw InvalidSyntax(SyntaxKind.FieldName, at)
        is FieldVerdict.NotLowerCase -> throw InvalidSyntax(SyntaxKind.FieldName, at)
        is FieldVerdict.ForbiddenOctet -> throw InvalidSyntax(SyntaxKind.FieldValue, at)
        is FieldVerdict.EdgeSpace -> throw InvalidSyntax(SyntaxKind.FieldValue, at)
        FieldVerdict.ConnectionSpecific -> throw InvalidSyntax(SyntaxKind.FieldName, 0)
        FieldVerdict.Accepted -> Unit
    }
}
