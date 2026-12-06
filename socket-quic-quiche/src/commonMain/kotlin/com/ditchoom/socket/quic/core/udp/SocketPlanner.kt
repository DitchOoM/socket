package com.ditchoom.socket.quic.core.udp

import com.ditchoom.socket.loop.Nanos
import com.ditchoom.socket.quic.PathKey

/**
 * Decides which sockets a server's listener holds beside itself: a strategy as an implementation. Pure: it opens no
 * descriptor and reads no clock of its own; the loop's set of the listener's sockets pulls its asks and tells it what
 * came of each. Loop thread.
 */
internal interface SocketPlanner {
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

/** The listener alone: never asks for a socket. Every platform's choice until a planner of its own is chosen. */
internal object SharedOnly : SocketPlanner {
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

/** The planner [choice] names, within [bounds]: the platform's own is [SharedOnly] on every platform today. */
internal fun plannerFor(
    choice: SocketChoice,
    bounds: SocketBounds,
): SocketPlanner =
    when (choice) {
        is SocketChoice.Platform -> SharedOnly
        is SocketChoice.Named -> choice.planner(bounds)
    }
