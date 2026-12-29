package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.SingleOwner
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.quiche.core.conn.MoveTo
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.LeftEnd
import com.ditchoom.quic.quiche.core.udp.MoveRefusal
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/** The socket a [Carriage] carries on now, if any: a [Held] one, or none. */
internal sealed interface Carrying {
    data object None : Carrying
}

/**
 * A socket the loop holds, named [ticket], on [network]: the one its connect opened on, or the one the ask that made it
 * named; [NetworkId.Unidentified] until a rehome names one. [pin] is how it was opened: on the default route, or pinned
 * to a network, which a rehome never looks at.
 */
internal class Held(
    val ticket: SocketTicket,
    val network: NetworkId,
    val pin: SocketPin = SocketPin.Default,
) : Carrying

/** A socket beside the carrying one, found by its ticket: one a move is to land on, or the one a landing left. */
internal sealed class BesideSocket(
    val held: Held,
) {
    /** Being made without waiting; its network is assumed a round trip of [prior]. */
    class Making(
        held: Held,
        val prior: RttPrior,
    ) : BesideSocket(held)

    /** One that is open, and read: the poller reports it as [token], and [input] is what it may hold. */
    sealed class Polled(
        held: Held,
        val token: Int,
        val input: SocketInput,
    ) : BesideSocket(held)

    /** Bound to [at], and written too: it can carry. */
    sealed class Open(
        held: Held,
        token: Int,
        input: SocketInput,
        val at: PeerKey,
    ) : Polled(held, token, input)

    /** Open for a move whose path is probed from it. */
    class Probed(
        held: Held,
        token: Int,
        input: SocketInput,
        at: PeerKey,
    ) : Open(held, token, input, at)

    /** No move is open for it: its path is proven, and it stays open (multipath) until a move takes it, or a further one needs the room. */
    class Spare(
        held: Held,
        token: Int,
        input: SocketInput,
        at: PeerKey,
    ) : Open(held, token, input, at)

    /**
     * The socket a landed move left, still read so what the peer had in flight to it reaches the connection; nothing is ever
     * sent from it. No clock ends it: a stock server never resends what it sent toward an address it left, so the socket
     * stays until an event ends it ([LeftEnd]): its own final failure, the connection's close point, or a further move (it is
     * read empty first). What the system says of a network is a hint and never ends it. The carrying socket's death or the
     * endpoint leaving takes it along.
     */
    class Left(
        held: Held,
        token: Int,
    ) : Polled(held, token, SocketInput())
}

/** What a socket may still hold; [ReceiveInput.Backlog] when its io holds some the poller never signals. */
@LoopOnly
internal class SocketInput {
    var now = ReceiveInput.Maybe
        private set

    /** The poller reports the socket: the next read looks, whatever the last one found. */
    fun mayHold() {
        if (now != ReceiveInput.Backlog) now = ReceiveInput.Maybe
    }

    /** A read says [found] of what is left. */
    fun read(found: ReceiveInput) {
        now = found
    }

    /** The socket [other] was kept for is the one this is kept for now: it may hold what [other] says, and is looked at. */
    fun follows(other: SocketInput) {
        now = other.now
        mayHold()
    }
}

/**
 * Which socket carries an endpoint's connection, and those a move has beside it: the loop's one record of it. Only [on]
 * moves a client's from one state to the next, and [held] a server's, on the loop thread. A connection makes one move at a
 * time, so a further one closes what is beside the carrying socket before it opens another.
 */
@SingleOwner(owner = "loop/Seat.kt")
internal sealed interface Carriage {
    /** A state with one socket at most: every state a server's endpoint can be in. */
    sealed interface Single : Carriage

    /** Sockets of the loop's own: [carrying], and those [beside] it. */
    sealed class Owned(
        val carrying: Held,
        val beside: List<BesideSocket>,
    ) : Carriage

    /** Before the endpoint joined its loop. */
    data object Unplaced : Single

    /** One socket of the loop's own, [carrying]. */
    class One(
        carrying: Held,
    ) : Owned(carrying, emptyList()),
        Single

    /** Several of the loop's own, at least one [beside]. */
    class Several(
        carrying: Held,
        beside: List<BesideSocket>,
    ) : Owned(carrying, beside)

    /** The caller's socket, the connection's first: never replaced or joined by a second. */
    data object Lent : Single

    /** The carrying socket died: the connection ends, and what it sends is dropped until the endpoint leaves. */
    data object Dead : Single

    /** Off the poller for good. */
    data object Left : Single
}

/** Whether an endpoint's socket carries: live, dead with its connection ending, or gone from the loop. */
internal enum class Carries { Live, Dead, Gone }

internal fun Carriage.carries(): Carries =
    when (this) {
        is Carriage.Unplaced, is Carriage.Owned, is Carriage.Lent -> Carries.Live
        is Carriage.Dead -> Carries.Dead
        is Carriage.Left -> Carries.Gone
    }

/** The socket a carriage carries on now: none before it is placed, once it is dead or left, or while it is lent. */
internal fun Carriage.carryingNow(): Carrying =
    when (this) {
        is Carriage.Owned -> carrying
        is Carriage.Unplaced, is Carriage.Lent, is Carriage.Dead, is Carriage.Left -> Carrying.None
    }

/** The sockets beside the carrying one, oldest first. */
internal fun Carriage.beside(): List<BesideSocket> =
    when (this) {
        is Carriage.Owned -> beside
        is Carriage.Unplaced, is Carriage.Lent, is Carriage.Dead, is Carriage.Left -> emptyList()
    }

/** An owned first socket on a network nobody named, as every server's is placed: shared, so placing allocates nothing. */
internal val ONE_FIRST = Carriage.One(Held(SocketTicket.FIRST, NetworkId.Unidentified))

/** What the loop hands a [Carriage]. An answer naming a ticket the carriage does not hold is a no-op in every state. */
internal sealed interface CarriageEvent

/** What happens to the carrying socket itself: the only events a server's endpoint takes. */
internal sealed interface SocketEvent : CarriageEvent {
    /** The endpoint joined its loop, carrying on its first socket, owned or lent as [first] says, on [network], pinned as [pin] says. */
    class Placed(
        val first: SocketOwnership,
        val network: NetworkId,
        val pin: SocketPin,
    ) : SocketEvent

    /**
     * The socket [ticket] names has its address on [network] now: one on no named network takes it, and one on another
     * network is only looked at: its connection moves to a new socket beside it when its edge asks. A ticket that no longer
     * carries is a no-op.
     */
    class Rehome(
        val ticket: SocketTicket,
        val network: NetworkId,
        telling: Telling,
    ) : SocketEvent {
        /** What the connection hears of it, where its socket is on [network]. */
        val fact: MoveFact =
            when (telling) {
                Telling.Connection -> MoveFact.OnNetwork
                Telling.LoopOnly -> MoveFact.None
            }
    }

    /** The carrying socket failed for good: the connection ends with [end]. */
    class CarryingDied(
        val end: ConnEnd,
    ) : SocketEvent

    /** The endpoint leaves its loop. */
    data object Leave : SocketEvent
}

/** What only a client's endpoint takes: its connection's asks, and what happens to a socket beside the carrying one. */
internal sealed interface ClientEvent : CarriageEvent

/** What [Endpoint.ask] hands on as it is: every client event but a promotion, whose drain the endpoint decides. */
internal sealed interface Asked : ClientEvent

/** What a promotion does with the socket it leaves: reads it on ([Kept]), keeps it whole ([Spare]), or closes it at once ([None]) past the close point. */
internal sealed interface LeftRead {
    data object None : LeftRead

    data object Kept : LeftRead

    /** Its path stays open: the socket, bound to [at], is read and written. */
    class Spare(
        val at: PeerKey,
    ) : LeftRead
}

/** What a client's connection asks of its sockets. */
internal sealed interface MoveEvent : ClientEvent {
    /**
     * The connection asks for socket [ticket] on [bind]'s address, on [network], whose round trip is assumed to be
     * [prior], pinned as [pin] says.
     */
    class OpenBeside(
        val ticket: SocketTicket,
        val bind: PeerKey,
        val prior: RttPrior,
        val network: NetworkId,
        val pin: SocketPin = SocketPin.Default,
    ) : MoveEvent,
        Asked

    /** The connection asks that socket [ticket] carry from now on, the one it leaves read as [left] says. */
    class Promote(
        val ticket: SocketTicket,
        val left: LeftRead,
    ) : MoveEvent

    /** Socket [ticket], opened for a move, stays open without one ([BesideSocket.Spare]). */
    class KeepBeside(
        val ticket: SocketTicket,
    ) : MoveEvent,
        Asked

    /** The connection wants socket [ticket], which does not carry, no more. */
    class CloseBeside(
        val ticket: SocketTicket,
    ) : MoveEvent,
        Asked
}

/** What the poller said as another socket took over: of the one that [carries] now, and of the one it leaves, [left], if that is read on. */
internal class TakenOver(
    val carries: PollerAnswer,
    val left: SocketTicket,
    val leaves: PollerAnswer,
)

/** What happens to a socket beside the carrying one: never the connection's end. */
internal sealed interface BesideEvent : ClientEvent {
    /** A pass's look at the sockets being made. */
    data object Made : BesideEvent

    /** Socket [ticket] failed: a read found it closed, or its io threw while it was read or made. */
    class BesideLost(
        val ticket: SocketTicket,
    ) : BesideEvent

    /** The connection reached its close point: left socket [ticket] is closed, if it is still read. */
    class DrainOver(
        val ticket: SocketTicket,
    ) : BesideEvent,
        Asked
}

/** What a step did: the next state, of kind [C], with at most one thing to tell the connection. */
internal sealed interface Step<out C : Carriage> {
    /** A step that keeps the connection: the only kind a move or the failure of a socket beside the carrying one can produce. */
    sealed interface Kept<out C : Carriage> : Step<C>

    /** Nothing changed. */
    data object Same : Kept<Nothing>

    /** The carriage is [next] now, and the connection is told [fact]. */
    class Moves<out C : Carriage>(
        val next: C,
        val fact: MoveFact,
    ) : Kept<C>

    /** The carrying socket failed: the carriage is [next] now, and the connection ends with [end]. */
    class Ends<out C : Carriage>(
        val next: C,
        val end: ConnEnd,
    ) : Step<C>
}

/** Who hears that a socket is on a network its edge names. */
internal enum class Telling {
    /** The connection too: the platform said something, and it sends at once. */
    Connection,

    /** The loop, for its record: the socket landed with no network's name. It is no news to a path that may be silent. */
    LoopOnly,
}

/** What a [Step.Moves] tells the connection. */
internal sealed interface MoveFact {
    data object None : MoveFact

    /** A socket opened for the move [to] names. */
    class Moved(
        val to: MoveTo,
    ) : MoveFact

    /** No socket [ticket] came of the move, as [why] says; the connection stays where it is. */
    class Refused(
        val ticket: SocketTicket,
        val why: MoveRefusal,
    ) : MoveFact

    /** Socket [ticket] carries from now on, both sockets polled as [polled] says. */
    class Promoted(
        val ticket: SocketTicket,
        val polled: TakenOver,
    ) : MoveFact

    /** Socket [ticket], open for a move, was lost: the move ends. */
    class BesideLost(
        val ticket: SocketTicket,
    ) : MoveFact

    /** The socket a landing left, [ticket], was closed, as [why] says; the connection records it. */
    class LeftClosed(
        val ticket: SocketTicket,
        val why: LeftEnd,
    ) : MoveFact

    /** The carrying socket is on the network a rehome named already, or took it: the connection sends at once. */
    data object OnNetwork : MoveFact
}
