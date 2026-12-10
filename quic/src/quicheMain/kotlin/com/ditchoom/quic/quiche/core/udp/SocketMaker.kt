package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.NativeSocketRefusal
import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.transport.loop.Poller
import com.ditchoom.transport.loop.SocketRef

/**
 * Opens and retires the sockets beside a server's listener, for its socket set. Loop thread, in the serve phase, after
 * every ready socket of the pass was read: the poller's set never changes under a wait's reports.
 */
internal interface SocketMaker {
    /** Opens a socket of [scope], has [home] watch it and read it dry, and only then publishes it to senders. */
    fun open(
        scope: SocketScope,
        parent: SocketTicket,
        home: SiblingHome,
    ): PlannerAnswer.ToOpen

    /** Takes the socket [ticket] names out of [home] (read dry as it leaves) and out of the table, and retires its descriptor. */
    fun retire(
        ticket: SocketTicket,
        home: SiblingHome,
    )

    /** A stack that opens nothing beside its listener. */
    object None : SocketMaker {
        private val refused = PlannerAnswer.Refused(OpenRefused.NoSiblings)

        override fun open(
            scope: SocketScope,
            parent: SocketTicket,
            home: SiblingHome,
        ): PlannerAnswer.ToOpen = refused

        override fun retire(
            ticket: SocketTicket,
            home: SiblingHome,
        ) = Unit
    }
}

/**
 * Where a listener's siblings are watched and read: its endpoint's slots on its loop's poller. Only the loop thread, in
 * the serve phase, holds one: a socket joins or leaves the poller's set only there.
 */
internal interface SiblingHome {
    /** Watches [sibling] in a poller slot of its own and reads what already waits on it; nothing is left watched unless [Watch.Watched]. */
    fun watch(sibling: Sibling): Watch

    /** Stops watching [sibling], gives its slot back and reads what reached it before it left the poller. */
    fun unwatch(sibling: Sibling)
}

/** What [SiblingHome.watch] did. */
internal sealed interface Watch {
    data object Watched : Watch

    /** The poller refused the sibling. */
    class Refused(
        val refusal: SocketRefusal,
    ) : Watch

    /** The listener's endpoint is on no loop yet: no serve phase runs before it is. */
    data object NoLoop : Watch
}

/** What a poller watches for [sibling]: its descriptor, fixed for its life. */
internal expect fun siblingRef(sibling: Sibling): SocketRef

/** Adds [sibling] to this poller as [token]; what the poller throws is the refusal, and nothing is watched then. */
internal fun Poller.watchSibling(
    sibling: Sibling,
    token: Int,
): Watch =
    try {
        add(siblingRef(sibling), token)
        Watch.Watched
    } catch (refused: Exception) {
        Watch.Refused(if (refused is NativeSocketRefusal) refused.refusal else SocketRefusal.Unmapped)
    }
