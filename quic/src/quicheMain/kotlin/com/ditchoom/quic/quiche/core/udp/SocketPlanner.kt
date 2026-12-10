package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.isWildcard
import com.ditchoom.transport.loop.Nanos

/**
 * Decides which sockets a server's listener holds beside itself: a strategy as an implementation. Pure: it opens no
 * descriptor and reads no clock of its own; the loop's set of the listener's sockets pulls its asks and tells it what
 * came of each. Loop thread.
 */
internal interface SocketPlanner {
    /** Whether [arrived] is told of what the listener reads: a planner that never asks for a socket by arrival is not. */
    val arrivals: Arrivals

    /** A datagram from [from] to [to] arrived on a socket of [on], broader than this planner could give it. */
    fun arrived(
        on: SocketScope,
        to: ArrivedOn,
        from: PathKey,
        now: Nanos,
    )

    /** A path's peer address was validated: its [tuple] may have a socket of its own. */
    fun validated(
        tuple: SocketScope.Tuple,
        now: Nanos,
    )

    /** The path record of [tuple] went away. */
    fun gone(
        tuple: SocketScope.Tuple,
        now: Nanos,
    )

    /** The next thing to do, pulled until [PlannerAsk.Nothing]: no list is made. */
    fun next(now: Nanos): PlannerAsk

    /** What came of [ask]. */
    fun answered(
        ask: PlannerAsk.Act,
        answer: PlannerAnswer,
        now: Nanos,
    )
}

/** What a planner asks of its set. */
internal sealed interface PlannerAsk {
    data object Nothing : PlannerAsk

    /** An ask the set acts on. */
    sealed interface Act : PlannerAsk

    /** Open a socket of [scope] beside [parent], the socket its datagrams arrive on until then. */
    class Open(
        val scope: SocketScope,
        val parent: SocketTicket,
    ) : Act

    /** Retire the socket [ticket] names, for [why]. */
    class Retire(
        val ticket: SocketTicket,
        val why: Retired,
    ) : Act
}

/** What came of a planner's ask. */
internal sealed interface PlannerAnswer {
    /** What a [PlannerAsk.Open] came to. */
    sealed interface ToOpen : PlannerAnswer

    /** Opened, read dry and published as [ticket]. */
    class Opened(
        val ticket: SocketTicket,
    ) : ToOpen

    /** Not opened, for [why]: the path stays on the socket it is on. */
    class Refused(
        val why: OpenRefused,
    ) : ToOpen

    /** The socket left the table; its descriptor closes once its last sender leaves. */
    data object Left : PlannerAnswer
}

/** Whether a planner is told of the datagrams its listener reads. */
internal enum class Arrivals { Unheard, Heard }

/** The listener alone: never asks for a socket. Linux's, Android's and every stack's without siblings. */
internal object SharedOnly : SocketPlanner {
    override val arrivals: Arrivals get() = Arrivals.Unheard

    override fun arrived(
        on: SocketScope,
        to: ArrivedOn,
        from: PathKey,
        now: Nanos,
    ) = Unit

    override fun validated(
        tuple: SocketScope.Tuple,
        now: Nanos,
    ) = Unit

    override fun gone(
        tuple: SocketScope.Tuple,
        now: Nanos,
    ) = Unit

    override fun next(now: Nanos): PlannerAsk = PlannerAsk.Nothing

    override fun answered(
        ask: PlannerAsk.Act,
        answer: PlannerAnswer,
        now: Nanos,
    ) = Unit
}

/** Which planner a server's listener runs: its platform's own, or one a test or a measurement names. */
internal sealed interface SocketChoice {
    data object Platform : SocketChoice

    class Named(
        val planner: (SocketBounds) -> SocketPlanner,
    ) : SocketChoice
}

/**
 * The planner [choice] names, within [bounds], for a listener bound to [bind] on a stack offering [siblings]. The
 * platform's own: a wildcard listener on Darwin holds a socket per local address its clients use ([PerLocalAddress],
 * asking [host] after addresses gone); every other listener, and every other kernel, the listener alone ([SharedOnly]).
 */
internal fun plannerFor(
    siblings: Siblings,
    bind: PathKey,
    choice: SocketChoice,
    bounds: SocketBounds,
    host: HostAddresses,
): SocketPlanner =
    when (choice) {
        is SocketChoice.Named -> choice.planner(bounds)
        is SocketChoice.Platform ->
            when (siblings) {
                is Siblings.None -> SharedOnly
                is Siblings.BySpecificity ->
                    when (siblings.kernel) {
                        Kernel.Darwin -> if (bind.isWildcard()) PerLocalAddress(bounds, host) else SharedOnly
                        Kernel.Linux -> SharedOnly
                    }
            }
    }

/**
 * What a listener holds beside itself: the [bounds] its table is sized from, the [planner] that decides, and which
 * datagrams the listener itself takes ([listener]), told to a planner that hears arrivals.
 */
internal class ListenerPlan(
    val bounds: SocketBounds,
    val planner: SocketPlanner,
    val listener: SocketScope,
)
