package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.transport.loop.DeadlineNode
import com.ditchoom.transport.loop.Nanos
import com.ditchoom.transport.loop.Span
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How many paths hold a socket: a count of leases, each taken and released by one path record. */
@JvmInline
internal value class Leases(
    val count: Int,
) {
    companion object {
        /** A member socket's: it lives by its address, not by the paths on it. */
        val NONE = Leases(0)
    }
}

/**
 * A socket a server's listener opened beside it, as the loop records it. Opening is not a state: open, bind and connect
 * run on the loop in one step. Retirement is an outcome ([Retired]), not a state.
 */
internal sealed interface PathSocket {
    /** Read and written; [heard] is its last receive. A member socket holds [Leases.NONE] and lives by its address. */
    class Live(
        val ticket: SocketTicket,
        val leases: Leases,
        val heard: Nanos,
    ) : PathSocket

    /** No lease left: still read and still answering, taken again by a new path on its tuple; retired at [until] by [wake]. */
    class Lingering(
        val ticket: SocketTicket,
        val until: Nanos,
        val wake: DeadlineNode,
    ) : PathSocket
}

/** The ticket naming [this] socket. */
internal fun PathSocket.ticket(): SocketTicket =
    when (this) {
        is PathSocket.Live -> ticket
        is PathSocket.Lingering -> ticket
    }

/** Why a socket left its listener's set. */
internal sealed interface Retired {
    /** The linger bound passed with no new lease. */
    data object Lingered : Retired

    /** Leased, but nothing was heard on it for the idle bound. */
    data object Idle : Retired

    /** The set was full and a new socket needed its place. */
    data object Evicted : Retired

    /** The host no longer has the socket's local address. */
    data object AddressGone : Retired

    /** Its io failed with [error]. */
    class Failed(
        val error: UdpError,
    ) : Retired

    /** The listener left its loop. */
    data object ListenerClosed : Retired
}

/** Why a socket a planner asked for was not opened: the path stays on the socket it is on. */
internal sealed interface OpenRefused {
    /** The platform refused it: EMFILE, EADDRINUSE, EADDRNOTAVAIL, ... */
    class ByPlatform(
        val refusal: SocketRefusal,
    ) : OpenRefused

    /** The set is at its bound and nothing in it can be evicted. */
    data object SetFull : OpenRefused

    /** An IPv6 link-local address needs a scope id a sibling is not bound with. */
    data object Unscoped : OpenRefused

    /** Inside the retry span after a platform refusal. */
    data object Backoff : OpenRefused

    /** This listener's stack opens no socket beside it. */
    data object NoSiblings : OpenRefused
}

/** How many sockets a listener holds beside itself, and how long each lives. */
internal class SocketBounds(
    /** Sockets bound to one local address. */
    val members: Int,
    /** Sockets bound and connected to one peer. */
    val paths: Int,
    /** A socket with no lease is retired this long after its last lease went. */
    val linger: Span,
    /** A leased socket that heard nothing this long is retired, and opened again once its path is busy. */
    val idle: Span,
    /** After a platform refusal no open is tried for this long. */
    val retry: Span,
) {
    /** Slots a listener's table needs for these bounds: its own and one per socket beside it. */
    val slots: Int get() = 1 + members + paths

    /**
     * These bounds within [siblings]' descriptor budget: at most half of the descriptors the process may still open are
     * spent beside the listener, members first, so the process keeps the rest. Without siblings nothing is.
     */
    fun within(siblings: Siblings): SocketBounds {
        val share =
            when (siblings) {
                is Siblings.None -> 0
                is Siblings.BySpecificity -> siblings.budget / 2
            }
        val members = minOf(members, share)
        val paths = minOf(paths, share - members)
        return if (members == this.members && paths == this.paths) this else SocketBounds(members, paths, linger, idle, retry)
    }

    companion object {
        /** Arm A's member bound and retry; the path, linger and idle bounds are measured in step 3. */
        val Default =
            SocketBounds(
                members = 32,
                paths = 0,
                linger = spanOf(3.seconds),
                idle = spanOf(30.seconds),
                retry = spanOf(1.seconds),
            )

        private fun spanOf(duration: Duration): Span = Span(duration.inWholeNanoseconds)
    }
}
