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
     * A DNS name in its wire form: every label ASCII (an internationalised label as its A-label, RFC 5890), lower case. Made only by
     * [Host.invoke] and [Host.parse], so a value of this type is always valid.
     *
     * A name written absolute (`example.com.`, RFC 1034 section 3.1) is another name than the relative `example.com`: a resolver tries no
     * search domain for it. The two are not equal, and [lookup] keeps the dot; [ascii], which certificates, SNI and the Host field are
     * made of, never has it.
     */
    @Value
    public class Name internal constructor(
        /** What a resolver is asked for: [ascii], with the dot of the root behind it when the name was written absolute. */
        public val lookup: String,
    ) : Host {
        /** The name without the dot of the root. */
        public val ascii: String = lookup.removeSuffix(".")

        override val sni: Sni get() = Sni.Name(this)

        override val certificateHost: String get() = ascii

        override fun equals(other: Any?): Boolean = other is Name && other.lookup == lookup

        override fun hashCode(): Int = lookup.hashCode()

        override fun toString(): String = lookup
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

    /**
     * The last label is a number in a form the URL Standard's "ends in a number" names (decimal digits, `0x` and hex digits, a bare
     * `0x`; one trailing dot allowed) and the text is no dotted decimal IPv4 address (`256.1.1.1`, `1.2.3`, `0x7f.0.0.1`, `010.0.0.1`: an
     * octet has no leading zero). Such a text is never a name, because a resolver would read it in another base.
     */
    public data object NumericLastLabel : HostProblem

    /** More than one dot ends the text (`example.com..`): one is the root of an absolute name, a second leaves an empty label. */
    public data object TrailingDots : HostProblem

    /** In brackets or with a colon, but no IPv6 address; [at] is where it stopped being one. */
    @Value
    public class BadIpv6(
        public val at: Int,
    ) : HostProblem

    /**
     * A zone (`%eth0`, `%25eth0`) starts at [at]. No host text names a local interface (RFC 6874 is not offered): an application that
     * means one gives it typed, `Host.Literal(IpAddress)` with the zone the address was parsed with (`IpAddress.parse`).
     */
    @Value
    public class ZoneInText(
        public val at: Int,
    ) : HostProblem
}

/** A host written in code that is none: `Host("")`. */
@Value
public class InvalidHost(
    public val text: String,
    public val problem: HostProblem,
) : IllegalArgumentException("not a host: '$text' ($problem)")

private val LABEL_DOTS = charArrayOf('.', '\u3002', '\uFF0E', '\uFF61')

private fun parseHost(text: String): HostParse {
    val bracketed = text.length > 1 && text.startsWith('[') && text.endsWith(']')
    val inner = if (bracketed) text.substring(1, text.length - 1) else text
    if (bracketed || ':' in inner) return literalOf(text, inner)
    val dotted = if (inner.any { it in LABEL_DOTS }) inner.map { if (it in LABEL_DOTS) '.' else it }.joinToString("") else inner
    scanHost(
        dotted.length,
        ends = { false },
        otherwise = { it >= ASCII_LIMIT },
        octet = { dotted[it].code },
        refused = { return HostParse.Invalid(text, it) },
    )
    val relative = dotted.removeSuffix(".")
    // A last label that is a number is, past the shared rules, a dotted decimal address.
    if (relative.last() in '0'..'9') {
        when (val ip = IpAddress.parse(relative)) {
            is IpParse.Parsed -> return HostParse.Parsed(Host.Literal(ip.address))
            is IpParse.Invalid -> Unit
        }
    }
    // An ASCII name is its own wire form, in lower case: the scan held its labels and its length to their bounds.
    if (dotted.all { it.code < ASCII_LIMIT }) return HostParse.Parsed(Host.Name(dotted.lowercase()))
    val labels = relative.split('.')
    val ascii = ArrayList<String>(labels.size)
    var start = 0
    for ((index, label) in labels.withIndex()) {
        val wire =
            when (val mapped = wireLabel(label)) {
                is WireLabel.Of -> mapped.text
                is WireLabel.LooksAscii -> return HostParse.Invalid(text, HostProblem.Forbidden(start + mapped.at))
            }
        if (wire.length > MAX_LABEL_OCTETS) return HostParse.Invalid(text, HostProblem.LabelTooLong(index))
        ascii += wire
        start += label.length + 1
    }
    val name = ascii.joinToString(".")
    if (name.length > MAX_NAME_OCTETS) return HostParse.Invalid(text, HostProblem.NameTooLong)
    return HostParse.Parsed(Host.Name(if (relative.length < dotted.length) "$name." else name))
}

private sealed interface WireLabel {
    class Of(
        val text: String,
    ) : WireLabel

    /** The character at [at] is not ASCII and the label is once in lower case (U+212A, the Kelvin sign, is `k`): it would be another name's. */
    class LooksAscii(
        val at: Int,
    ) : WireLabel
}

private fun wireLabel(label: String): WireLabel {
    val lower = label.lowercase()
    val foreign = label.indexOfFirst { it.code >= ASCII_LIMIT }
    return when {
        foreign < 0 -> WireLabel.Of(lower)
        lower.all { it.code < ASCII_LIMIT } -> WireLabel.LooksAscii(foreign)
        else -> WireLabel.Of("xn--" + punycode(lower))
    }
}

private fun literalOf(
    text: String,
    inner: String,
): HostParse {
    val zone = inner.indexOf('%')
    if (zone >= 0) return HostParse.Invalid(text, HostProblem.ZoneInText(zone))
    val read = IpAddress.parse(inner)
    if (read is IpParse.Parsed && read.address is IpAddress.V6) return HostParse.Parsed(Host.Literal(read.address))
    val problem = if (read is IpParse.Invalid) read.problem else IpProblem.BadIpv6(0)
    return HostParse.Invalid(
        text,
        when (problem) {
            is IpProblem.BadZone -> HostProblem.ZoneInText(problem.at)
            is IpProblem.BadIpv6 -> HostProblem.BadIpv6(problem.at)
            is IpProblem.BadIpv4 -> HostProblem.BadIpv6(problem.at)
            IpProblem.Empty -> HostProblem.Empty
        },
    )
}

private const val ASCII_LIMIT = 0x80
