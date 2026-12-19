package com.ditchoom.address

/** Where a connect goes, and who must answer there. */
public sealed interface Dial {
    /** The host to verify the peer against: the TLS server name and the certificate's reference identity. */
    public val identity: Host

    /** The port the first attempt goes to. */
    public val primaryPort: Port

    /**
     * A host and port. A name resolves through the connect's name resolution and its addresses race (RFC 8305); a literal is one
     * attempt.
     */
    public data class HostPort(
        public val host: Host,
        public val port: Port,
    ) : Dial {
        override val identity: Host get() = host

        override val primaryPort: Port get() = port

        override fun toString(): String = if (host is Host.Literal && host.address.family == IpFamily.V6) "[$host]:$port" else "$host:$port"
    }

    /**
     * Resolved endpoints, dialed in the order given, each expected to present [identity]. Non-empty by construction. Each
     * endpoint has its own port: a peer's global address and its NAT-mapped pair do not share one.
     */
    public class Endpoints(
        public val first: SocketAddress,
        public val more: List<SocketAddress> = emptyList(),
        override val identity: Host,
    ) : Dial {
        override val primaryPort: Port get() = first.port

        /** Every endpoint, in the order they are dialed. */
        public val all: List<SocketAddress> get() = listOf(first) + more

        override fun equals(other: Any?): Boolean =
            other is Endpoints && other.first == first && other.more == more && other.identity == identity

        override fun hashCode(): Int = 31 * (31 * first.hashCode() + more.hashCode()) + identity.hashCode()

        override fun toString(): String = "${all.joinToString(",")} as $identity"
    }

    public companion object {
        /** `Dial("example.com", 443)`: a host and port written in code; throws [InvalidDial] for either one that is none. */
        public operator fun invoke(
            host: String,
            port: Int,
        ): HostPort =
            when (val parsed = Port.parse(port.toString())) {
                is PortParse.Parsed -> invoke(host, parsed.port)
                is PortParse.Invalid -> throw InvalidDial(DialProblem.BadPort(if (port <= 0) PortProblem.Zero else PortProblem.AboveMax))
            }

        /** `Dial("example.com", port)`: a host written in code on a [Port] already checked; throws [InvalidDial] for a host that is none. */
        public operator fun invoke(
            host: String,
            port: Port,
        ): HostPort =
            when (val parsed = Host.parse(host)) {
                is HostParse.Parsed -> HostPort(parsed.host, port)
                is HostParse.Invalid -> throw InvalidDial(DialProblem.BadHost(parsed.problem))
            }

        /** [host] on [port], both already checked: it cannot fail. */
        public operator fun invoke(
            host: Host,
            port: Port,
        ): HostPort = HostPort(host, port)

        /** `example.com:443`, `[::1]:8443`, `10.0.0.5:22` from user input; never throws. */
        public fun parse(hostPort: String): DialParse = parseDial(hostPort)

        /** `127.0.0.1` or `::1` on [port]: the test and local-server case. */
        public fun loopback(
            port: Port,
            family: IpFamily = IpFamily.V4,
        ): HostPort =
            HostPort(
                Host.Literal(if (family == IpFamily.V4) IpAddress.LoopbackV4 else IpAddress.LoopbackV6),
                port,
            )
    }
}

/** What [Dial.parse] made of a text. */
public sealed interface DialParse {
    /** The text is the dial [dial]. */
    public data class Parsed(
        public val dial: Dial.HostPort,
    ) : DialParse

    /** The text is no host and port, for [problem]. */
    public data class Invalid(
        public val text: String,
        public val problem: DialProblem,
    ) : DialParse
}

/** Why a text is no host and port. */
public sealed interface DialProblem {
    /** The host part is none. */
    public data class BadHost(
        public val problem: HostProblem,
    ) : DialProblem

    /** The port part is none. */
    public data class BadPort(
        public val problem: PortProblem,
    ) : DialProblem

    /** No `:port`. */
    public data object NoPort : DialProblem

    /** `::1:443` is ambiguous: an IPv6 address with a port is bracketed, `[::1]:443` (Go's SplitHostPort refuses it too). */
    public data object UnbracketedIpv6 : DialProblem
}

/** A dial written in code that is none: `Dial("", 443)`. */
public class InvalidDial(
    public val problem: DialProblem,
) : IllegalArgumentException("not a host and port: $problem")

private fun parseDial(text: String): DialParse {
    fun invalid(problem: DialProblem) = DialParse.Invalid(text, problem)
    val split =
        if (text.startsWith('[')) {
            val close = text.indexOf(']')
            if (close < 0 || close + 1 >= text.length || text[close + 1] != ':') return invalid(DialProblem.NoPort)
            text.substring(0, close + 1) to text.substring(close + 2)
        } else {
            val colon = text.lastIndexOf(':')
            if (colon < 0) return invalid(DialProblem.NoPort)
            if (text.indexOf(':') != colon) return invalid(DialProblem.UnbracketedIpv6)
            text.substring(0, colon) to text.substring(colon + 1)
        }
    val host =
        when (val parsed = Host.parse(split.first)) {
            is HostParse.Parsed -> parsed.host
            is HostParse.Invalid -> return invalid(DialProblem.BadHost(parsed.problem))
        }
    return when (val port = Port.parse(split.second)) {
        is PortParse.Parsed -> DialParse.Parsed(Dial.HostPort(host, port.port))
        is PortParse.Invalid -> invalid(DialProblem.BadPort(port.problem))
    }
}

/** Where a connect was going when it failed. */
public sealed interface Dialed {
    /** The connect's target, whether or not one endpoint of it is known. */
    public val dial: Dial

    /** The connect's own target: the platform raced the endpoints itself, or no endpoint was reached yet. */
    public data class Target(
        override val dial: Dial,
    ) : Dialed {
        override fun toString(): String = dial.toString()
    }

    /** One resolved endpoint of [target] failed: the attempt made, so its address is known. */
    public data class Endpoint(
        public val address: SocketAddress,
        public val target: Dial,
    ) : Dialed {
        override val dial: Dial get() = target

        override fun toString(): String = "$address for ${target.identity}"
    }
}
