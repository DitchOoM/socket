package com.ditchoom.udp

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.transport.DatagramCloseReason
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.LocalAddress
import kotlin.jvm.JvmInline

// File-level so the [Ecn] entry constructors can reference them (an enum's entries are initialized
// before its companion object, so companion consts are off-limits in entry arguments).

/** Congestion Experienced (11) — the only in-range ECN codepoint above the ignore-listed 0/1/2. */
private const val CE_CODEPOINT = 3

/** Read-side sentinel codepoint for an unreported ECN value. */
private const val UNKNOWN_CODEPOINT = -1

/** Mask selecting the ECN field — the low 2 bits — of a TOS / Traffic-Class octet. */
private const val ECN_FIELD_MASK = 0x3

/** Read-side absent-state raw encoding for [HopLimit] (kept private; the type is the contract). */
private const val HOP_LIMIT_UNKNOWN_RAW = -1

/** Largest value of a TTL / Hop Limit octet. */
private const val HOP_LIMIT_MAX = 255

/**
 * The ECN (Explicit Congestion Notification) codepoint of a datagram — RFC 3168 / RFC 9331 (L4S).
 *
 * The two low bits of the IP TOS / Traffic Class octet. **Read-side only**: [Unknown] is the typed
 * absent state for a platform that cannot report the received codepoint (per the §7.2 degradation
 * policy). The send side speaks [EcnPreference], which has no unknown to misuse — "never a valid
 * send value" used to be documentation on this type; now it is a type distinction.
 */
@ExperimentalDatagramApi
enum class Ecn(
    val codepoint: Int,
) {
    /** Not ECN-Capable Transport (00). */
    NotEct(0),

    /** ECN-Capable Transport, ECT(1) (01). */
    Ect1(1),

    /** ECN-Capable Transport, ECT(0) (10). */
    Ect0(2),

    /** Congestion Experienced (11). */
    Ce(CE_CODEPOINT),

    /** The received codepoint is unavailable on this platform (read-side sentinel only). */
    Unknown(UNKNOWN_CODEPOINT),
    ;

    @ExperimentalDatagramApi
    companion object {
        /** Map the low 2 bits of a TOS/TClass octet to an [Ecn]; [Unknown] for out-of-range input. */
        fun fromCodepoint(value: Int): Ecn {
            val field = value and ECN_FIELD_MASK
            return entries.firstOrNull { it.codepoint == field } ?: Unknown
        }
    }
}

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
 * A received TTL / hop limit (RFC 791 §3.1 TTL / RFC 8200 §3 Hop Limit), or the typed absent state
 * [Unknown] when the platform cannot report it (the §7.2 degradation policy — availability is
 * advertised by [DatagramCapabilities.hopLimitReceive]).
 *
 * Zero-alloc by construction: `@JvmInline` over the raw octet, stored as a bare `Int` field in
 * [Datagram]. Never use `HopLimit?` or put it in a generic position — that boxes.
 */
@ExperimentalDatagramApi
@JvmInline
value class HopLimit private constructor(
    private val raw: Int,
) {
    /** Whether the platform reported a hop limit for this datagram. */
    val isKnown: Boolean get() = raw != HOP_LIMIT_UNKNOWN_RAW

    /** The reported hop limit (0..255). @throws IllegalStateException when [isKnown] is false. */
    val value: Int
        get() {
            check(isKnown) { "hop limit was not reported by the platform" }
            return raw
        }

    @ExperimentalDatagramApi
    companion object {
        /** The platform did not report a hop limit — the §7.2 typed absent state. */
        val Unknown: HopLimit = HopLimit(HOP_LIMIT_UNKNOWN_RAW)

        /** A reported hop limit; [value] must be a valid octet (0..255). */
        fun of(value: Int): HopLimit {
            require(value in 0..HOP_LIMIT_MAX) { "hop limit must be 0..255: $value" }
            return HopLimit(value)
        }
    }
}

/**
 * One received datagram: a zero-copy [payload] plus who sent it plus the read-side control plane.
 *
 * **Ownership:** [payload] transfers to the caller — release or pool it as usual. Each [DatagramSource.receive] returns exactly one whole message; datagram
 * boundaries are never dissolved (contrast the byte-stream shape, where reads are an unframed river).
 *
 * Control-plane read fields ([ecn], [localAddress], [hopLimit]) carry the §7.2 **typed absent states**
 * ([Ecn.Unknown], [LocalAddress.Unknown], [HopLimit.Unknown]) when the platform cannot report them —
 * consumers query [HopLimit.isKnown] / [LocalAddress.isKnown], never assume. Whether a field is *ever*
 * populated is advertised by [DatagramSource.capabilities]. The absent states are flat (bare `Int` /
 * bare reference fields): a received datagram still costs exactly one allocation — provided the
 * receive path passes all five constructor arguments explicitly; a defaulted [localAddress] rides
 * the default-arguments bridge, which boxes it transiently (see [LocalAddress]'s KDoc).
 */
@ExperimentalDatagramApi
class Datagram(
    /** The message bytes; ownership transfers to the caller. */
    val payload: PlatformBuffer,
    /** The source endpoint. On a connected source this equals [ConnectedDatagramSource.peer]. */
    val peer: SocketAddress,
    /** Received ECN codepoint, or [Ecn.Unknown] if the platform cannot report it. */
    val ecn: Ecn = Ecn.Unknown,
    /** Which local IP received this datagram (IP_PKTINFO), or [LocalAddress.Unknown]. */
    val localAddress: LocalAddress = LocalAddress.Unknown,
    /** Received TTL / hop limit, or [HopLimit.Unknown]. */
    val hopLimit: HopLimit = HopLimit.Unknown,
)

/**
 * The send-side DiffServ request: [OsDefault] leaves the OS marking alone, [Code] stamps a codepoint. Advisory — a platform
 * without [DatagramCapability.DscpSend] sends unmarked. No sentinel: the "leave it" state is a value of its own.
 */
@ExperimentalDatagramApi
sealed interface Dscp {
    /** No per-send DiffServ change is requested. */
    data object OsDefault : Dscp

    /** Stamp the DiffServ codepoint [value] (0..63, the upper 6 bits of the TOS / Traffic Class octet). */
    class Code(
        val value: Int,
    ) : Dscp {
        init {
            require(value in 0..DSCP_MAX) { "dscp must be 0..63: $value" }
        }

        override fun toString(): String = "Dscp.Code($value)"
    }
}

private const val DSCP_MAX = 63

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
    class Hops(
        val value: Int,
    ) : HopLimitPreference {
        init {
            require(value in 0..HOP_LIMIT_MAX) { "hop limit must be 0..255: $value" }
        }

        override fun toString(): String = "HopLimitPreference.Hops($value)"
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
    class From(
        val address: SocketAddress,
    ) : SourceAddress {
        override fun toString(): String = "SourceAddress.From($address)"
    }
}

/**
 * The send-side control plane. Every field defaults to "OS default". A field's real effect is bounded by
 * [DatagramSink.capabilities]: an **advisory** one the platform lacks ([dscp], [hopLimit]) is a documented no-op; a
 * **correctness-critical** one it lacks ([fragmentation]) is advertised absent and never silently no-op'd (see §7.2).
 * Reuse a single instance across sends to stay zero-alloc; [Default] is the shared "everything OS default" value.
 */
@ExperimentalDatagramApi
class DatagramSendOptions(
    /** ECN request for the outgoing datagram; [EcnPreference.OsDefault] asks for no stamp. */
    val ecn: EcnPreference = EcnPreference.OsDefault,
    /** DiffServ request. Advisory. */
    val dscp: Dscp = Dscp.OsDefault,
    /** [Fragmentation.DontFragment] sets the IP Don't-Fragment bit. Correctness-critical. */
    val fragmentation: Fragmentation = Fragmentation.Allowed,
    /** TTL / hop limit request. Advisory. */
    val hopLimit: HopLimitPreference = HopLimitPreference.OsDefault,
    /** The source local IP (IP_PKTINFO) for a multi-homed reply, or [SourceAddress.Os]. */
    val source: SourceAddress = SourceAddress.Os,
) {
    @ExperimentalDatagramApi
    companion object {
        /** The shared "everything OS default" options: the zero-alloc default send path. */
        val Default: DatagramSendOptions = DatagramSendOptions()
    }
}

/**
 * The result of a datagram read.
 *
 * [Received] carries the whole [Datagram]; [Closed] signals the source will yield no more datagrams
 * (the socket/connection ended), always with a typed [Closed.reason] the consumer can downcast
 * (e.g. a QUIC error). Raw UDP and QUIC datagrams share it.
 */
@ExperimentalDatagramApi
sealed interface DatagramReadResult {
    /** A datagram was received. */
    @ExperimentalDatagramApi
    data class Received(
        val datagram: Datagram,
    ) : DatagramReadResult

    /**
     * The source is closed and will produce no further datagrams. [reason] is always non-null and
     * typed: [DatagramCloseReason.Normal] for an orderly close (the default — bare `Closed()` stays
     * source-compatible), [DatagramCloseReason.OsError] for a raw platform failure, or a downstream
     * taxonomy arm (e.g. a QUIC error) via [DatagramCloseReason] supertyping. Implementations may
     * cache their terminal instance; repeated post-close receives may return the same object.
     */
    @ExperimentalDatagramApi
    data class Closed(
        val reason: DatagramCloseReason = DatagramCloseReason.Normal,
    ) : DatagramReadResult
}

/**
 * An outbound datagram for [AddressedDatagramSink.sendBatch]: payload, its REQUIRED destination, and
 * its control plane. Mirrors the arguments of [AddressedDatagramSink.send]; a connected batch has no
 * per-element type at all (see [ConnectedDatagramSink.sendBatch]) because a fixed-peer batch has
 * nothing per-element left but the payload.
 */
@ExperimentalDatagramApi
class OutboundDatagram(
    val payload: ReadBuffer,
    val to: SocketAddress,
    val options: DatagramSendOptions = DatagramSendOptions.Default,
)
