package com.ditchoom.address

import com.ditchoom.outcome.Value

/** What a connect names: a DNS name, or an IP literal. Never both, never blank. */
public sealed interface Host {
    /** The TLS server_name this host is sent as (RFC 6066 section 3): a name is; a literal never is. */
    public val sni: Sni

    /**
     * The host a server certificate is matched against: a name in its A-label form, an IP literal without its zone (a zone names a
     * local interface and is no part of the address a certificate carries) and without brackets. A TLS library is handed this
     * text at its boundary and never parses a host of its own.
     */
    public val certificateHost: String

    /**
     * A DNS name in its wire form: every label ASCII (an internationalised label as its A-label, RFC 5890), lower case, no
     * trailing dot. Made only by [Host.invoke] and [Host.parse], so a value of this type is always valid.
     */
    @Value
    public class Name internal constructor(
        public val ascii: String,
    ) : Host {
        override val sni: Sni get() = Sni.Name(this)

        override val certificateHost: String get() = ascii

        override fun equals(other: Any?): Boolean = other is Name && other.ascii == ascii

        override fun hashCode(): Int = ascii.hashCode()

        override fun toString(): String = ascii
    }

    /** An IP literal: dialed as is, never resolved. */
    @Value
    public class Literal(
        public val address: IpAddress,
    ) : Host {
        override val sni: Sni get() = Sni.None

        override val certificateHost: String get() = address.withoutZone().toString()

        override fun equals(other: Any?): Boolean = other is Literal && other.address == address

        override fun hashCode(): Int = address.hashCode()

        override fun toString(): String = address.toString()
    }

    public companion object {
        /** `localhost`. The resolver answers it as loopback without a query (RFC 6761); the type gives it no special case. */
        public val Localhost: Name = Name("localhost")

        /** A host written in code; throws [InvalidHost] for text that is none. */
        public operator fun invoke(text: String): Host =
            when (val parsed = parse(text)) {
                is HostParse.Parsed -> parsed.host
                is HostParse.Invalid -> throw InvalidHost(parsed.text, parsed.problem)
            }

        /** Text a user typed or a file held: never throws. */
        public fun parse(text: String): HostParse = parseHost(text)
    }
}

/** The server name a TLS client sends. */
public sealed interface Sni {
    /** None: the peer is an IP literal. */
    public data object None : Sni

    /** The name [name]. */
    @Value
    public class Name(
        public val name: Host.Name,
    ) : Sni {
        override fun equals(other: Any?): Boolean = other is Name && other.name == name

        override fun hashCode(): Int = name.hashCode()
    }
}

/** What [Host.parse] made of a text. */
public sealed interface HostParse {
    /** The text is the host [host]. */
    @Value
    public class Parsed(
        public val host: Host,
    ) : HostParse

    /** The text is no host, for [problem]. */
    @Value
    public class Invalid(
        public val text: String,
        public val problem: HostProblem,
    ) : HostParse
}

/** Why a text is no host. Positions are indexes into the text after trailing dots and brackets are taken off. */
public sealed interface HostProblem {
    /** Empty, or only dots. */
    public data object Empty : HostProblem

    /** Two dots in a row (`a..b`), or a leading dot. */
    public data object EmptyLabel : HostProblem

    /** Label number [label] (from 0) is over 63 octets once in ASCII form. */
    @Value
    public class LabelTooLong(
        public val label: Int,
    ) : HostProblem

    /** The name is over 253 octets once in ASCII form. */
    public data object NameTooLong : HostProblem

    /** The character at [at] is none of letters, digits, `-` and `_`. */
    @Value
    public class Forbidden(
        public val at: Int,
    ) : HostProblem

    /** The last label is all digits but the text is no IPv4 address (`256.1.1.1`, `1.2.3`): the WHATWG URL host rule. */
    public data object NumericLastLabel : HostProblem

    /** In brackets or with a colon, but no IPv6 address; [at] is where it stopped being one. */
    @Value
    public class BadIpv6(
        public val at: Int,
    ) : HostProblem

    /** An IPv6 address whose zone names no interface; [at] is where the zone starts. */
    @Value
    public class BadZone(
        public val at: Int,
    ) : HostProblem
}

/** A host written in code that is none: `Host("")`. */
public data class InvalidHost(
    public val text: String,
    public val problem: HostProblem,
) : IllegalArgumentException("not a host: '$text' ($problem)")

private const val MAX_LABEL_OCTETS = 63
private const val MAX_NAME_OCTETS = 253
private val LABEL_DOTS = charArrayOf('.', '\u3002', '\uFF0E', '\uFF61')

private fun parseHost(text: String): HostParse {
    val bracketed = text.length > 1 && text.startsWith('[') && text.endsWith(']')
    val inner = if (bracketed) text.substring(1, text.length - 1) else text
    if (bracketed || ':' in inner) return literalOf(text, inner)
    val trimmed = inner.trimEnd(*LABEL_DOTS)
    if (trimmed.isEmpty()) return HostParse.Invalid(text, HostProblem.Empty)
    val labels = trimmed.split(*LABEL_DOTS)
    if (labels.last().all { it in '0'..'9' }) {
        return when (val ip = IpAddress.parse(trimmed)) {
            is IpParse.Parsed -> HostParse.Parsed(Host.Literal(ip.address))
            is IpParse.Invalid -> HostParse.Invalid(text, HostProblem.NumericLastLabel)
        }
    }
    val ascii = ArrayList<String>(labels.size)
    for ((index, label) in labels.withIndex()) {
        if (label.isEmpty()) return HostParse.Invalid(text, HostProblem.EmptyLabel)
        val wire = if (label.all { it.code < ASCII_LIMIT }) label.lowercase() else "xn--" + punycode(label.lowercase())
        if (wire.length > MAX_LABEL_OCTETS) return HostParse.Invalid(text, HostProblem.LabelTooLong(index))
        ascii += wire
    }
    val name = ascii.joinToString(".")
    if (name.length > MAX_NAME_OCTETS) return HostParse.Invalid(text, HostProblem.NameTooLong)
    val forbidden = name.indexOfFirst { !(it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' || it == '.') }
    if (forbidden >= 0) return HostParse.Invalid(text, HostProblem.Forbidden(forbidden))
    return HostParse.Parsed(Host.Name(name))
}

private fun literalOf(
    text: String,
    inner: String,
): HostParse =
    when (val ip = IpAddress.parse(inner)) {
        is IpParse.Parsed ->
            if (ip.address is IpAddress.V6) {
                HostParse.Parsed(
                    Host.Literal(ip.address),
                )
            } else {
                HostParse.Invalid(text, HostProblem.BadIpv6(0))
            }
        is IpParse.Invalid ->
            HostParse.Invalid(
                text,
                when (val problem = ip.problem) {
                    is IpProblem.BadZone -> HostProblem.BadZone(problem.at)
                    is IpProblem.BadIpv6 -> HostProblem.BadIpv6(problem.at)
                    is IpProblem.BadIpv4 -> HostProblem.BadIpv6(problem.at)
                    IpProblem.Empty -> HostProblem.Empty
                },
            )
    }

private const val ASCII_LIMIT = 0x80
