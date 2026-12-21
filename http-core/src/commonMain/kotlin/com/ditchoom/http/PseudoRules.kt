package com.ditchoom.http

import com.ditchoom.buffer.ReadBuffer
import kotlin.jvm.JvmInline

/** A pseudo-header (RFC 9113 §8.3, RFC 9114 §4.3, RFC 8441 §4 for `:protocol`). */
@InternalHttpApi
public enum class Pseudo(
    public val text: String,
) {
    Method(":method"),
    Scheme(":scheme"),
    Authority(":authority"),
    Path(":path"),
    Protocol(":protocol"),
    Status(":status"),

    /** A `:`-led name that is none of the above. */
    Unknown(""),
}

/** What kind of field section a pseudo-header appears in. */
@InternalHttpApi
public enum class MessageShape {
    Request,
    Response,
    Trailers,
}

/** The pseudo-headers a section has shown so far: one bit each, no object. */
@InternalHttpApi
@JvmInline
public value class PseudoSeen private constructor(
    private val bits: Int,
) {
    public fun has(pseudo: Pseudo): Boolean = bits and (1 shl pseudo.ordinal) != 0

    public operator fun plus(pseudo: Pseudo): PseudoSeen = PseudoSeen(bits or (1 shl pseudo.ordinal))

    public companion object {
        public val None: PseudoSeen = PseudoSeen(0)
    }
}

/** What [PseudoRules] found of a pseudo-header or of the set a section carried. */
@InternalHttpApi
public sealed interface PseudoVerdict {
    public object Accepted : PseudoVerdict

    /** A section that broke a rule: [pseudo] is the one it concerns. */
    public sealed interface Refused : PseudoVerdict {
        public val pseudo: Pseudo
    }

    /** [pseudo] is unknown or not allowed in this kind of section (a request's in a response, any in trailers, `:scheme` or `:path` of a CONNECT). */
    public class Unexpected(
        override val pseudo: Pseudo,
    ) : Refused {
        override fun toString(): String = "Unexpected($pseudo)"
    }

    /** [pseudo] came after a regular field (RFC 9113 §8.3, RFC 9114 §4.3). */
    public class AfterRegularField(
        override val pseudo: Pseudo,
    ) : Refused {
        override fun toString(): String = "AfterRegularField($pseudo)"
    }

    /** [pseudo] appeared twice. */
    public class Duplicate(
        override val pseudo: Pseudo,
    ) : Refused {
        override fun toString(): String = "Duplicate($pseudo)"
    }

    /** A mandatory [pseudo] is absent (RFC 9113 §8.3.1, RFC 9114 §4.3.1). */
    public class Missing(
        override val pseudo: Pseudo,
    ) : Refused {
        override fun toString(): String = "Missing($pseudo)"
    }

    /** [pseudo] is empty where it may not be: `:path` of an http or https request. */
    public class Empty(
        override val pseudo: Pseudo,
    ) : Refused {
        override fun toString(): String = "Empty($pseudo)"
    }
}

/**
 * The pseudo-header rules HTTP/2 (RFC 9113 §8.3) and HTTP/3 (RFC 9114 §4.3) state in the same words: which are allowed
 * where, before every regular field, none twice, the request's mandatory set, a CONNECT's shorter one, `:path` not
 * empty, `:status` three digits. Nothing here throws, and a passing answer allocates nothing.
 */
@InternalHttpApi
public object PseudoRules {
    /** The pseudo-header named by [name] (with its leading `:`). */
    public fun pseudoOf(name: CharSequence): Pseudo {
        for (p in KNOWN) if (p.text.length == name.length && sameText(p.text, name)) return p
        return Pseudo.Unknown
    }

    /** The pseudo-header named by the octets of [buffer] at `[from, to)` (with its leading `:`). */
    public fun pseudoOf(
        buffer: ReadBuffer,
        from: Int,
        to: Int,
    ): Pseudo {
        for (p in KNOWN) {
            if (p.text.length != to - from) continue
            var same = true
            for (i in p.text.indices) if ((buffer[from + i].toInt() and 0xFF) != p.text[i].code) same = false
            if (same) return p
        }
        return Pseudo.Unknown
    }

    /** Whether a [shape] section may carry [pseudo]. */
    public fun allows(
        shape: MessageShape,
        pseudo: Pseudo,
    ): Boolean =
        when (shape) {
            MessageShape.Request -> pseudo != Pseudo.Status && pseudo != Pseudo.Unknown
            MessageShape.Response -> pseudo == Pseudo.Status
            MessageShape.Trailers -> false
        }

    /**
     * [pseudo], the next one of a [shape] section, held to the rules; [seen] is what came before it and [afterRegular]
     * whether a regular field already did. Asked in that order: allowed, in place, not twice.
     */
    public fun admit(
        shape: MessageShape,
        pseudo: Pseudo,
        seen: PseudoSeen,
        afterRegular: Boolean,
    ): PseudoVerdict =
        when {
            !allows(shape, pseudo) -> PseudoVerdict.Unexpected(pseudo)
            afterRegular -> PseudoVerdict.AfterRegularField(pseudo)
            seen.has(pseudo) -> PseudoVerdict.Duplicate(pseudo)
            else -> PseudoVerdict.Accepted
        }

    /**
     * The set a request carried, [seen]: `:method`, `:scheme` and `:path` (RFC 9113 §8.3.1, RFC 9114 §4.3.1); a plain
     * [connect] names its target in `:method` and `:authority` alone (RFC 9113 §8.5, RFC 9114 §4.4) and carries neither
     * `:scheme` nor `:path`. An Extended CONNECT (RFC 8441, RFC 9220) is not a plain one.
     */
    public fun checkRequestSet(
        seen: PseudoSeen,
        connect: Boolean,
    ): PseudoVerdict {
        val mandatory = if (connect) CONNECT_MANDATORY else REQUEST_MANDATORY
        for (p in mandatory) if (!seen.has(p)) return PseudoVerdict.Missing(p)
        if (connect) {
            if (seen.has(Pseudo.Scheme)) return PseudoVerdict.Unexpected(Pseudo.Scheme)
            if (seen.has(Pseudo.Path)) return PseudoVerdict.Unexpected(Pseudo.Path)
        }
        return PseudoVerdict.Accepted
    }

    /** An http or https request names a path: `:path` is empty only for another scheme (RFC 9113 §8.3.1, RFC 9114 §4.3.1). */
    public fun checkPath(
        pathIsEmpty: Boolean,
        schemeIsWeb: Boolean,
    ): PseudoVerdict = if (pathIsEmpty && schemeIsWeb) PseudoVerdict.Empty(Pseudo.Path) else PseudoVerdict.Accepted

    /** Whether the scheme [text] is `http` or `https`. */
    public fun isWebScheme(text: CharSequence): Boolean = sameText("http", text) || sameText("https", text)

    /** Whether the octets of [buffer] at `[from, to)` are the scheme `http` or `https`. */
    public fun isWebScheme(
        buffer: ReadBuffer,
        from: Int,
        to: Int,
    ): Boolean = octetsAre(buffer, from, to, "http") || octetsAre(buffer, from, to, "https")

    /** The `:status` of [text]: exactly three digits, 100 to 599 (RFC 9113 §8.3.2, RFC 9114 §4.3.2), else [StatusParse.malformed]. */
    public fun statusCode(text: CharSequence): StatusParse = statusOf(text.length) { text[it].code }

    /** The `:status` of the octets of [buffer] at `[from, to)`; as [statusCode]. */
    public fun statusCode(
        buffer: ReadBuffer,
        from: Int,
        to: Int,
    ): StatusParse = statusOf(to - from) { buffer[from + it].toInt() and 0xFF }

    private inline fun statusOf(
        length: Int,
        octet: (Int) -> Int,
    ): StatusParse {
        if (length != 3) return StatusParse.malformed
        var code = 0
        for (i in 0 until 3) {
            val d = octet(i) - '0'.code
            if (d !in 0..9) return StatusParse.malformed
            code = code * 10 + d
        }
        return if (code in 100..599) StatusParse.of(code) else StatusParse.malformed
    }

    private fun octetsAre(
        buffer: ReadBuffer,
        from: Int,
        to: Int,
        text: String,
    ): Boolean {
        if (to - from != text.length) return false
        for (i in text.indices) if ((buffer[from + i].toInt() and 0xFF) != text[i].code) return false
        return true
    }

    private fun sameText(
        known: String,
        text: CharSequence,
    ): Boolean {
        if (known.length != text.length) return false
        for (i in known.indices) if (known[i] != text[i]) return false
        return true
    }

    private val KNOWN = Pseudo.entries.filter { it != Pseudo.Unknown }.toTypedArray()
    private val REQUEST_MANDATORY = arrayOf(Pseudo.Method, Pseudo.Scheme, Pseudo.Path)
    private val CONNECT_MANDATORY = arrayOf(Pseudo.Method, Pseudo.Authority)
}

/**
 * The outcome of reading a `:status`: a [Status], or malformed. One `Int` and no object, so the hot decode paths stay
 * allocation-free; the code is reachable only through [fold], which makes the caller answer for the malformed case.
 */
@InternalHttpApi
@JvmInline
public value class StatusParse private constructor(
    private val raw: Int,
) {
    /** [parsed] with the status when it read as one, else [malformed]. */
    public inline fun <R> fold(
        parsed: (Status) -> R,
        malformed: () -> R,
    ): R = if (isParsed) parsed(Status(code())) else malformed()

    @PublishedApi
    internal val isParsed: Boolean get() = raw != MALFORMED

    @PublishedApi
    internal fun code(): Int = raw

    public companion object {
        private const val MALFORMED = 0

        /** Not three digits in 100..599. */
        public val malformed: StatusParse = StatusParse(MALFORMED)

        /** A status read from the wire; [code] is in 100..599. */
        internal fun of(code: Int): StatusParse = StatusParse(code)
    }
}
