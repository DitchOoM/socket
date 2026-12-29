package com.ditchoom.address

import com.ditchoom.outcome.Value
import kotlin.jvm.JvmInline

/** The IP family of an [IpAddress]. */
public enum class IpFamily {
    V4,
    V6,
}

/**
 * An IP address as its number: every spelling of one address is one value (`::1` equals `0:0:0:0:0:0:0:1`). The family is
 * the case, never stored apart from the bits.
 */
public sealed interface IpAddress {
    /** The family, derived from the case. */
    public val family: IpFamily

    /** IPv4-mapped IPv6 (`::ffff:192.0.2.7`, as a dual-stack socket reports one) as its [V4]; any other address as is. */
    public fun unmapped(): IpAddress

    /** This address with no interface zone: an IPv6 address with a zone as its zone-free self, anything else as is. */
    public fun withoutZone(): IpAddress

    /** An IPv4 address; [bits] is the address in network order, most significant octet first. */
    @Value
    public class V4(
        public val bits: Int,
    ) : IpAddress {
        override val family: IpFamily get() = IpFamily.V4

        override fun unmapped(): IpAddress = this

        override fun withoutZone(): IpAddress = this

        override fun equals(other: Any?): Boolean = other is V4 && other.bits == bits

        override fun hashCode(): Int = bits

        override fun toString(): String = formatV4(bits)
    }

    /** An IPv6 address; [hi] and [lo] are its upper and lower 64 bits, [zone] the interface a link-local one is reached over. */
    @Value
    public class V6(
        public val hi: Long,
        public val lo: Long,
        public val zone: Zone = Zone.None,
    ) : IpAddress {
        override val family: IpFamily get() = IpFamily.V6

        /** Whether this is an IPv4 address as IPv6 writes it, `::ffff:a.b.c.d`. */
        internal val isMapped: Boolean get() = hi == 0L && (lo ushr MAPPED_SHIFT) == MAPPED_PREFIX

        override fun unmapped(): IpAddress = if (isMapped) V4(lo.toInt()) else this

        override fun withoutZone(): IpAddress = if (zone == Zone.None) this else V6(hi, lo, Zone.None)

        override fun equals(other: Any?): Boolean = other is V6 && other.hi == hi && other.lo == lo && other.zone == zone

        override fun hashCode(): Int = 31 * (31 * hi.hashCode() + lo.hashCode()) + zone.hashCode()

        override fun toString(): String = formatV6(hi, lo, zone)
    }

    public companion object {
        /** `127.0.0.1`. */
        public val LoopbackV4: V4 = V4(LOOPBACK_V4_BITS)

        /** `::1`. */
        public val LoopbackV6: V6 = V6(0L, 1L)

        /** An address written in code; throws [InvalidIpAddress] for text that is none. */
        public operator fun invoke(text: String): IpAddress =
            when (val parsed = parse(text)) {
                is IpParse.Parsed -> parsed.address
                is IpParse.Invalid -> throw InvalidIpAddress(parsed.text, parsed.problem)
            }

        /** Text a user typed, a file held or a platform printed: never throws. A name is no address and is [IpParse.Invalid]. */
        public fun parse(text: String): IpParse = parseIpAddress(text)
    }
}

/** What [IpAddress.parse] made of a text. */
public sealed interface IpParse {
    /** The text is the address [address]. */
    @Value
    public class Parsed(
        public val address: IpAddress,
    ) : IpParse

    /** The text is no IP address, for [problem]. */
    @Value
    public class Invalid(
        public val text: String,
        public val problem: IpProblem,
    ) : IpParse
}

/** Why a text is no IP address. Positions are indexes into the text that was parsed. */
public sealed interface IpProblem {
    /** The text is empty. */
    public data object Empty : IpProblem

    /** The text has no colon and is not a dotted IPv4 address; [at] is where it stopped being one. */
    @Value
    public class BadIpv4(
        public val at: Int,
    ) : IpProblem

    /** The text has a colon and is not an IPv6 address; [at] is where it stopped being one. */
    @Value
    public class BadIpv6(
        public val at: Int,
    ) : IpProblem

    /** The part after `%` names no interface; [at] is where it starts. */
    @Value
    public class BadZone(
        public val at: Int,
    ) : IpProblem
}

/** An address written in code that is none: `IpAddress("1.2.3")`. */
@Value
public class InvalidIpAddress internal constructor(
    public val text: String,
    public val problem: IpProblem,
) : IllegalArgumentException("not an IP address: '$text' ($problem)")

/** Which interface a link-local IPv6 address is reached over (RFC 4007 section 11). */
public sealed interface Zone {
    /** No zone. */
    public data object None : Zone

    /** The interface by its index: `fe80::1%3`. */
    @Value
    public class Index(
        public val index: InterfaceIndex,
    ) : Zone {
        override fun equals(other: Any?): Boolean = other is Index && other.index == index

        override fun hashCode(): Int = index.hashCode()

        override fun toString(): String = index.value.toString()
    }

    /** The interface by its name: `fe80::1%en0`; a dial turns it into an index. */
    @Value
    public class Named(
        public val name: InterfaceName,
    ) : Zone {
        override fun equals(other: Any?): Boolean = other is Named && other.name == name

        override fun hashCode(): Int = name.hashCode()

        override fun toString(): String = name.value
    }
}

/**
 * An OS network-interface index: the stable per-link handle the kernel assigns each interface. A value class so it cannot
 * be swapped with an unrelated number (a route metric, a port, a count) at a call site.
 */
@JvmInline
public value class InterfaceIndex(
    public val value: Long,
)

/** An OS network-interface name (`en0`, `eth0`): not empty, no `%`, no space, no `/`, no brackets. */
@JvmInline
public value class InterfaceName(
    public val value: String,
) : NetworkMatch {
    init {
        if (value.isEmpty() || value.any { it == '%' || it == '/' || it == '[' || it == ']' || it.isWhitespace() }) {
            throw InvalidInterfaceName(value)
        }
    }

    override fun toString(): String = value
}

/** An interface name written in code that is none. */
@Value
public class InvalidInterfaceName internal constructor(
    public val name: String,
) : IllegalArgumentException("not an interface name: '$name'")

internal const val LOOPBACK_V4_BITS: Int = 0x7F000001
private const val MAPPED_SHIFT = 32
private const val MAPPED_PREFIX = 0xffffL
