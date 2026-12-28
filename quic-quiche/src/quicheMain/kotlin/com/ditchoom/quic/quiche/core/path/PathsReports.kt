@file:Suppress("ktlint:standard:filename") // rule Q names the file path/Paths*: what a report of the system comes to is read here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.NetworkChangeKind
import com.ditchoom.quic.quiche.core.life.ConnEnd

/**
 * What the operating system said about the network, as a connection is told it, and all that follows from it: this is the one table of
 * reports, read by a client's machine and by a server alike. Each is a hint: it may make the connection probe or judge its path sooner, and
 * never ends it. The report is already old when it is acted on, and data may still flow.
 */
internal enum class NetworkChange(
    /** What an observer is told of it. */
    val kind: NetworkChangeKind,
    /** What the connection knows of its network after it. */
    val known: AfterReport,
    /** What it does about it at once. */
    val step: NetworkStep,
) {
    /** A usable network appeared where there was none. */
    Usable(NetworkChangeKind.Usable, AfterReport.Is(NetworkKnown.Usable), NetworkStep.Nudge),

    /** The usable network changed to another one under the carrying socket's address: a socket on a port of its own is asked on it. */
    Rehomed(NetworkChangeKind.Rehomed, AfterReport.Is(NetworkKnown.Usable), NetworkStep.Nudge),

    /** No usable network at all. */
    Gone(NetworkChangeKind.Gone, AfterReport.Is(NetworkKnown.NoNetwork), NetworkStep.Wait),

    /** A usable network without the local address the connection's socket is bound to, which it does not follow. */
    Moved(NetworkChangeKind.Moved, AfterReport.Is(NetworkKnown.AddressAbsent), NetworkStep.Probe),

    /** The network the connection's socket is pinned to is reported gone: the pinned socket stays, and nothing moves it. */
    PinnedLost(NetworkChangeKind.PinnedLost, AfterReport.Is(NetworkKnown.PinnedGone), NetworkStep.Probe),

    /** The platform said something of its network, which is usable as before, while the path was silent: the path may carry again. */
    News(NetworkChangeKind.News, AfterReport.AsBefore, NetworkStep.Probe),
}

/** What a connection knows of its network once a report came. */
internal sealed interface AfterReport {
    /** The report says nothing of the network the last one did not. */
    data object AsBefore : AfterReport

    class Is(
        val now: NetworkKnown,
    ) : AfterReport
}

/** What a connection last heard about its network, and what is so for as long as it stands. */
internal enum class NetworkKnown(
    /** Whether the carrying path is taken to work, or to be dark until a datagram comes. */
    val carrying: Carrying,
    /** What an idle timeout ends the connection as. */
    val idleEnd: IdleEnd,
) {
    /** A usable network, or a datagram arrived since the last report. */
    Usable(Carrying.Alive, IdleEnd.IdleTimeout),

    /** No usable network was reported. */
    NoNetwork(Carrying.Dark, IdleEnd.NetworkLost),

    /** A usable network without the socket's address was reported. */
    AddressAbsent(Carrying.Dark, IdleEnd.AddressGone),

    /** The network the socket is pinned to was reported gone. */
    PinnedGone(Carrying.Dark, IdleEnd.NetworkLost),
}

/** The name of the end an idle timeout makes. */
internal enum class IdleEnd {
    /** [ConnEnd.IdleTimeout], as quiche says it. */
    IdleTimeout,

    /** [ConnEnd.NetworkLost]. */
    NetworkLost,

    /** [ConnEnd.LocalAddressGone]. */
    AddressGone,
}

/** What a connection does about a change. None of it ends the connection. */
internal enum class NetworkStep {
    /** Have quiche send its probes at once: what the outage lost is resent now and answered in one round trip. */
    Nudge,

    /**
     * Probe the socket it has, and the path a move is testing, at once: a peer that answers shows the report was stale, and a socket that cannot send fails
     * on its own, and is replaced or ends the connection ([OnSocketLoss][com.ditchoom.quic.quiche.core.udp.OnSocketLoss]). Nothing moves and no other network is used.
     */
    Probe,

    /** Keep the connection: the idle timeout still bounds an outage, and a usable network nudges it. */
    Wait,
}

/** Whether the probes a report asks for leave in this turn. */
internal enum class Probes { Leave, Wait }

/**
 * When a report of the system's next has the carrying path probed: the first one at once, each further one a first wait after the last at the
 * soonest, as the questions about a path under test ([Pace.reported]). A report that comes sooner is owed
 * and not dropped, as the last probes may have been lost a moment before the path carried again; however many come, one is owed.
 *
 * A place in [NetworkWatch], which takes the steps, and no object of each connection's: most never hear a report, and share [AtOnce].
 */
internal sealed interface ReportProbes {
    /** No report came yet. */
    data object AtOnce : ReportProbes

    /** A report's probes leave at once from [from] on. */
    class Free(
        val from: Nanos,
    ) : ReportProbes

    /** A report came too soon: its probes leave at [due]. */
    class Owed(
        val due: Nanos,
    ) : ReportProbes
}
