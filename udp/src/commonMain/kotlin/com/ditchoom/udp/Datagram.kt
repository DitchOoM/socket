package com.ditchoom.udp

import com.ditchoom.address.SocketAddress
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.outcome.Value
import com.ditchoom.transport.ExperimentalDatagramApi

/**
 * The send-side ECN request — what to ask the OS to stamp on an outgoing datagram, distinct from the
 * read-side [Ecn] verdict. The split removes the surface's last double-booked value: [Ecn.Unknown]
 * used to mean both "the platform could not report the received codepoint" (read) and "leave the OS
 * default" (send), and only KDoc kept the two apart. Here an unstampable preference is
 * unrepresentable — there is no `Unknown` entry to pass.
 *
 * Entries are singletons, so a [DatagramSendOptions] carrying one allocates nothing. The four
 * stamping entries mirror [Ecn]'s codepoints and are frozen by RFC 3168 — ECN is two bits and the
 * codepoint space is full — so the two types can never drift apart.
 */
@ExperimentalDatagramApi
enum class EcnPreference {
    /**
     * Leave the OS default: no per-send TOS / Traffic Class change is requested. The
     * [DatagramSendOptions.Default] value — a *choice*, not an unknown reading.
     */
    OsDefault,

    /** Stamp Not ECN-Capable Transport (00). */
    NotEct,

    /** Stamp ECN-Capable Transport, ECT(1) (01). */
    Ect1,

    /** Stamp ECN-Capable Transport, ECT(0) (10). */
    Ect0,

    /** Stamp Congestion Experienced (11). */
    Ce,
    ;

    /**
     * The wire codepoint to stamp — total for the four stamping entries, and a caller bug for
     * [OsDefault] surfaced eagerly (the same gated-accessor contract as [HopLimit.value]): a send
     * path checks for [OsDefault] first and skips the sockopt entirely.
     */
    val codepoint: Int
        get() =
            when (this) {
                OsDefault -> throw IllegalStateException("OsDefault stamps nothing; check for it before asking")
                NotEct -> Ecn.NotEct.codepoint
                Ect1 -> Ecn.Ect1.codepoint
                Ect0 -> Ecn.Ect0.codepoint
                Ce -> Ecn.Ce.codepoint
            }
}

/**
 * The send-side DiffServ request: [OsDefault] leaves the OS marking alone, [Code] stamps a codepoint. Advisory — a platform
 * without [DatagramCapability.DscpSend] sends unmarked. No sentinel: the "leave it" state is a value of its own.
 */
@ExperimentalDatagramApi
sealed interface Dscp {
    /** No per-send DiffServ change is requested. */
    data object OsDefault : Dscp

    /** Stamp the DiffServ codepoint [value] (0..63, the upper 6 bits of the TOS / Traffic Class octet). */
    @Value
    class Code private constructor(
        val value: Int,
    ) : Dscp {
        /** What [of] made: the codepoint, or the refusal of a value outside 0..63. */
        sealed interface Made {
            /** [dscp] is the codepoint asked for. */
            @Value
            class Ok(
                val dscp: Code,
            ) : Made

            /** The value was outside 0..63; [given] is what was asked for. [OsDefault] leaves the marking alone. */
            @Value
            class OutOfRange(
                val given: Int,
            ) : Made
        }

        override fun toString(): String = "Dscp.Code($value)"

        companion object {
            /** The codepoint of [value], or [Made.OutOfRange]. */
            fun of(value: Int): Made = if (value in 0..DSCP_MAX) Made.Ok(Code(value)) else Made.OutOfRange(value)
        }
    }
}

private const val DSCP_MAX = 63

/** Largest value of a TTL / Hop Limit octet. */
private const val HOP_LIMIT_MAX = 255

/**
 * Whether the network may split a datagram. [DontFragment] sets the IP Don't-Fragment bit (quiche sets it for PMTU).
 * **Correctness-critical:** a platform without [DatagramCapability.DontFragment] advertises it absent and never silently
 * ignores it.
 */
@ExperimentalDatagramApi
enum class Fragmentation {
    /** The OS default: the datagram may be fragmented. */
    Allowed,

    /** Set the IP Don't-Fragment bit. */
    DontFragment,
}

/**
 * The send-side TTL / hop limit request, distinct from the read-side [HopLimit] (as [EcnPreference] is from [Ecn]): the
 * received "unreported" state cannot be asked for, and "leave the OS default" cannot be read. Advisory.
 */
@ExperimentalDatagramApi
sealed interface HopLimitPreference {
    /** No per-send TTL / hop limit change is requested. */
    data object OsDefault : HopLimitPreference

    /** Send with a TTL / hop limit of [value] (0..255). */
    @Value
    class Hops private constructor(
        val value: Int,
    ) : HopLimitPreference {
        /** What [of] made: the preference, or the refusal of a value outside 0..255. */
        sealed interface Made {
            /** [hops] is the preference asked for. */
            @Value
            class Ok(
                val hops: Hops,
            ) : Made

            /** The value was outside 0..255; [given] is what was asked for. [OsDefault] leaves the OS default. */
            @Value
            class OutOfRange(
                val given: Int,
            ) : Made
        }

        override fun toString(): String = "HopLimitPreference.Hops($value)"

        companion object {
            /** The preference of [value], or [Made.OutOfRange]. */
            fun of(value: Int): Made = if (value in 0..HOP_LIMIT_MAX) Made.Ok(Hops(value)) else Made.OutOfRange(value)
        }
    }
}

/**
 * Which local IP a datagram leaves from. [Os] lets routing choose; [From] pins the source (IP_PKTINFO) for a multi-homed
 * reply. A platform without [DatagramCapability.SourceAddressSelect] sends from the OS's choice.
 */
@ExperimentalDatagramApi
sealed interface SourceAddress {
    /** OS routing picks the source. */
    data object Os : SourceAddress

    /** Leave from [address]. */
    @Value
    class From(
        val address: SocketAddress,
    ) : SourceAddress {
        override fun toString(): String = "SourceAddress.From($address)"
    }
}

/**
 * The send-side control plane. Every field defaults to "OS default". A field's real effect is bounded by
 * [OnePeerDatagramChannel.capabilities]: an **advisory** one the platform lacks ([dscp], [hopLimit]) is a documented no-op; a
 * **correctness-critical** one it lacks ([fragmentation]) is advertised absent and never silently no-op'd (see §7.2).
 * Reuse a single instance across sends to stay zero-alloc; [Default] is the shared "everything OS default" value.
 */
@Value
@ExperimentalDatagramApi
class DatagramSendOptions private constructor(
    /** ECN request for the outgoing datagram; [EcnPreference.OsDefault] asks for no stamp. */
    val ecn: EcnPreference,
    /** DiffServ request. Advisory. */
    val dscp: Dscp,
    /** [Fragmentation.DontFragment] sets the IP Don't-Fragment bit. Correctness-critical. */
    val fragmentation: Fragmentation,
    /** TTL / hop limit request. Advisory. */
    val hopLimit: HopLimitPreference,
    /** The source local IP (IP_PKTINFO) for a multi-homed reply, or [SourceAddress.Os]. */
    val source: SourceAddress,
) {
    /** These options asking for [ecn] on the outgoing datagram. */
    fun withEcn(ecn: EcnPreference): DatagramSendOptions = DatagramSendOptions(ecn, dscp, fragmentation, hopLimit, source)

    /** These options asking for [dscp]. Advisory. */
    fun withDscp(dscp: Dscp): DatagramSendOptions = DatagramSendOptions(ecn, dscp, fragmentation, hopLimit, source)

    /** These options asking for [fragmentation]. Correctness-critical. */
    fun withFragmentation(fragmentation: Fragmentation): DatagramSendOptions =
        DatagramSendOptions(ecn, dscp, fragmentation, hopLimit, source)

    /** These options asking for [hopLimit]. Advisory. */
    fun withHopLimit(hopLimit: HopLimitPreference): DatagramSendOptions = DatagramSendOptions(ecn, dscp, fragmentation, hopLimit, source)

    /** These options sending from [source]. */
    fun withSource(source: SourceAddress): DatagramSendOptions = DatagramSendOptions(ecn, dscp, fragmentation, hopLimit, source)

    @ExperimentalDatagramApi
    companion object {
        /** The shared "everything OS default" options: the zero-alloc default send path. */
        val Default: DatagramSendOptions =
            DatagramSendOptions(
                EcnPreference.OsDefault,
                Dscp.OsDefault,
                Fragmentation.Allowed,
                HopLimitPreference.OsDefault,
                SourceAddress.Os,
            )
    }
}
