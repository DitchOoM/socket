package com.ditchoom.quic.quiche.replay.conditions

import com.ditchoom.quic.tuning.HandshakePacing
import kotlin.jvm.JvmInline
import kotlin.time.Duration

/**
 * The network a connection lived through, as a script: what the link did in each window of time and what the OS said
 * when. Derived from a walk's recording by [RecordingToConditions] and replayed against a real core client and server
 * by [ConditionReplay], which asserts the outcome, never the datagrams. Times count from the script's start, when the
 * replayed connection is opened on [start]. Nothing here names a real address or network handle.
 */
internal data class Conditions(
    val name: String,
    /** Where the script came from, anonymised: a walk, a lane, a window. */
    val source: String,
    val family: Family,
    val evidence: Evidence,
    /** The network the connection is opened on. */
    val start: NetUp,
    /** How often the replayed client echoes, each echo held until the last one was answered. */
    val echoEvery: Duration,
    val idleTimeout: Duration,
    /** Contiguous from zero to [runFor]: what the link did. */
    val link: List<LinkWindow>,
    /** What the OS said, in time order. */
    val os: List<OsEvent>,
    val runFor: Duration,
    /** Bytes in each echo: the walk probe's 16, or more to hold data in flight across an outage. */
    val echoBytes: Int = PROBE_ECHO_BYTES,
    /** How both ends retransmit their handshake. */
    val handshakePacing: HandshakePacing = HandshakePacing.Adaptive(),
    /**
     * When every client address in use goes dark for good, the OS saying nothing: an access point or a NAT that stops
     * forwarding for the sockets it knows. A socket opened afterwards carries.
     */
    val strands: List<Duration> = emptyList(),
    /**
     * Spans in which the socket the connection carries on at the span's start takes nothing more: its sends are refused
     * (the system's send queue for it is full, as a phone's network framework held 16 sends and then none for a minute and
     * more), while the link beyond it is as [link] says, and its receives go on. A socket opened later is not held.
     */
    val socketFull: List<TimeSpan> = emptyList(),
    /**
     * Spans in which a fresh connection to the same peer over the same network got through, known from other connections
     * of the phone: the link carries in them whatever [link] derived from this one's own datagrams. Kept for reporting
     * what each one was used for.
     */
    val openings: List<TimeSpan> = emptyList(),
    /**
     * What an [LinkWindow.Outage] does with a datagram sent into it: lost (the network as dead), or held and delivered as the outage ends (a
     * queue that emptied late). Neither is known from the phone's side alone.
     */
    val outage: OutageIs = OutageIs.Loss,
)

/** A span of the script's time. */
internal data class TimeSpan(
    val from: Duration,
    val until: Duration,
)

internal enum class OutageIs { Loss, Held }

/** The walk probe's echo size. */
internal const val PROBE_ECHO_BYTES = 16

internal enum class Family { V4, V6 }

/** What the script's link windows were derived from. */
internal enum class Evidence {
    /** Our recording alone: delay from echo round trips, loss from requests that went unanswered, split evenly. */
    ClientOnly,

    /** Both ends' recordings: loss per direction from datagrams one end sent and the other never received. */
    BothEnds,
}

/** A network the OS named: its kind, and its order of first appearance in the recording in place of its handle. */
internal data class NetHandle(
    val kind: NetKind,
    val ordinal: Int,
)

internal enum class NetKind { Wifi, Cellular, Ethernet, Other }

/** What the OS said about a network's internet access. */
internal enum class Validation { Validated, Pending, Unobserved }

/** A usable network: the OS's default one. */
internal data class NetUp(
    val network: NetHandle,
    val validation: Validation,
)

/** Where the route to the peer leaves from, as the connection's network feed asks it. */
internal sealed interface RouteFrom {
    /** The address the connection's socket is bound to. */
    data object Bound : RouteFrom

    /** Another address: a documentation address, distinct per real address. */
    data class Other(
        val address: String,
    ) : RouteFrom

    /** No address of the connection's family that routes. */
    data object NoRoute : RouteFrom
}

/** One thing the OS said. */
internal sealed interface OsEvent {
    val at: Duration

    data class Offline(
        override val at: Duration,
    ) : OsEvent

    data class Up(
        override val at: Duration,
        val up: NetUp,
    ) : OsEvent

    /** The link addresses changed, and with them where the route to the peer leaves from. */
    data class Route(
        override val at: Duration,
        val route: RouteFrom,
    ) : OsEvent
}

/** One-way delay, drawn per datagram between [min] and [max]. */
internal data class DelayRange(
    val min: Duration,
    val max: Duration,
)

/** A loss probability in thousandths. */
@JvmInline
internal value class PerMille(
    val value: Int,
)

/** What the link did from [from] until [until]. */
internal sealed interface LinkWindow {
    val from: Duration
    val until: Duration

    /** Nothing was delivered, either way. */
    data class Outage(
        override val from: Duration,
        override val until: Duration,
    ) : LinkWindow

    data class Flowing(
        override val from: Duration,
        override val until: Duration,
        val delay: DelayRange,
        val lossToPeer: PerMille,
        val lossFromPeer: PerMille,
        /** The share of datagrams delivered twice, the second copy within the window's delay range after the first. */
        val duplicate: PerMille = PerMille(0),
    ) : LinkWindow
}

/** When the connection could carry traffic again after the script's last disruption. */
internal sealed interface Usable {
    data class At(
        val at: Duration,
    ) : Usable

    /** The script has no disruption: nothing to come back from. */
    data object Undisturbed : Usable

    /** The network never came back with a route to the peer and a flowing link. */
    data object Never : Usable
}

/**
 * The instant the connection could carry traffic again after the script's last disruption: the OS has a network up,
 * a route to the peer leaves from some address (the bound one, or another the client migrates to), and the link
 * flows. A new network or a route from another address counts as a disruption, as Android ties a socket to the
 * network it was opened on and a new address is a new path.
 */
internal fun Conditions.usableAgain(): Usable {
    val outages = link.filterIsInstance<LinkWindow.Outage>()
    if (os.isEmpty() && outages.isEmpty()) return Usable.Undisturbed
    var state = OsState(Reach.Up, start.network, RouteFrom.Bound)
    var since = Duration.ZERO
    for (event in os.sortedBy { it.at }) {
        val next = state.after(event)
        if (next.usable() && (!state.usable() || next.network != state.network || next.route != state.route)) since = event.at
        state = next
    }
    if (!state.usable()) return Usable.Never
    return Usable.At(maxOf(since, outages.filter { it.until > since }.maxOfOrNull { it.until } ?: since))
}

private enum class Reach { Up, Down }

private data class OsState(
    val reach: Reach,
    val network: NetHandle,
    val route: RouteFrom,
) {
    fun usable(): Boolean = reach == Reach.Up && route != RouteFrom.NoRoute

    fun after(event: OsEvent): OsState =
        when (event) {
            is OsEvent.Offline -> copy(reach = Reach.Down)
            is OsEvent.Up -> copy(reach = Reach.Up, network = event.up.network)
            is OsEvent.Route -> copy(route = event.route)
        }
}
