package com.ditchoom.socket.quic.core.path

import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.PeerMigrationPermission
import com.ditchoom.socket.quic.connPeerMigrationPermission
import com.ditchoom.socket.quic.core.life.QuicheConnRef
import com.ditchoom.socket.quic.core.observe.Confined
import com.ditchoom.socket.quic.core.observe.SingleOwner
import com.ditchoom.socket.quic.core.time.Nanos
import com.ditchoom.socket.quic.core.time.RttPrior
import com.ditchoom.socket.quic.core.time.Span
import com.ditchoom.socket.quic.core.time.WakeSink
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.quic.core.udp.SocketTicket
import com.ditchoom.socket.transport.NetworkId

/**
 * Where a client's socket is wanted: [bind]'s address, on a network assumed to have a round trip of [prior], which the
 * edge names [network]; [NetworkId.Unidentified] when it cannot tell, and the loop takes the first a rehome names.
 * [named] is the network the monitor named at the reading that wanted it: a want under the same name is the same
 * want, whichever link turns out to carry the address. [pin] is how its socket opens: on the default route, or pinned
 * to a standby network. [need] says whether the connection must follow it, or only takes it when it costs nothing.
 */
internal class MoveWanted(
    val bind: PathKey,
    val prior: RttPrior,
    val network: NetworkId = NetworkId.Unidentified,
    val named: NetworkId = network,
    val pin: SocketPin = SocketPin.Default,
    val need: Need = Need.Required,
    val next: NextRung = NextRung.Same,
)

/** Where a silent path's rebind ladder asks at its next rung once this want's rung was asked. */
internal sealed interface NextRung {
    /** Where this want says again. */
    data object Same : NextRung

    /** Where [wanted] says: a standby link's rung is followed by the default route's, should the path stay silent. */
    class Then(
        val wanted: MoveWanted,
    ) : NextRung
}

/** The want a ladder owes at the rung after this one's. */
internal fun MoveWanted.afterRung(): MoveWanted =
    when (val n = next) {
        is NextRung.Same -> this
        is NextRung.Then -> n.wanted
    }

/** Whether a connection must follow a want, or may let it pass. */
internal enum class Need {
    /** The path it is on is going: with no way to follow, the connection ends. */
    Required,

    /**
     * The path it is on works (a way back off the standby link): the move is taken only with a spare id in hand, never
     * waited for, and a move that cannot be made leaves the connection where it is.
     */
    Optional,
}

/**
 * Whether a client's socket waits to move. The path from a new address needs a spare destination id, which the peer
 * sends to the address the socket is on; a socket that left it before the id came could never receive one.
 */
@SingleOwner(owner = "path/PathsHold.kt")
internal sealed interface HeldMove {
    data object None : HeldMove

    /**
     * The socket is wanted where [wanted] says and waits for a spare id, or for a landing to end; with no spare id the
     * move is final once [darkAt] passes in silence.
     */
    class Waiting(
        val wanted: MoveWanted,
        val darkAt: Nanos,
    ) : HeldMove
}

/** Whether a move already open goes where a new want says. */
internal enum class Served { Already, Not }

/** Whether this want goes where [other] does: the same address, whatever the port, under the same named network and pin. */
internal fun MoveWanted.serves(other: MoveWanted): Served =
    if (bind.sameAddress(other.bind) && named == other.named && pin.sameAs(other.pin)) Served.Already else Served.Not

/** Whether a socket bound to this key already serves [wanted]: on its address, whatever the port or network. */
internal fun PathKey.carries(wanted: MoveWanted): Served = if (sameAddress(wanted.bind)) Served.Already else Served.Not

/** Whether this pin and [other] route the same way: both by the default route, or both pinned to one network. */
internal fun SocketPin.sameAs(other: SocketPin): Boolean =
    when (this) {
        is SocketPin.Default -> other is SocketPin.Default
        is SocketPin.Network -> other is SocketPin.Network && other.id == id
    }

/** Whether this key and [other] name one address, whatever their ports. */
internal fun PathKey.sameAddress(other: PathKey): Boolean = family == other.family && hi == other.hi && lo == other.lo

/**
 * This want, asked later than the reading that named its network (a later rung, a move released after waiting): the
 * network may have changed since, so it names none, and the loop takes the one the next rehome names. A pinned want
 * keeps its network: the pin names it.
 */
internal fun MoveWanted.unnamed(): MoveWanted =
    when (pin) {
        is SocketPin.Default -> MoveWanted(bind, prior, NetworkId.Unidentified, named, need = need)
        is SocketPin.Network -> this
    }

/** What a client whose socket is wanted on another address answers. */
internal enum class Want {
    /** The socket is being moved. */
    Moving,

    /** The socket waits where it is for a spare id from the peer. */
    Waiting,

    /** The peer gave no spare id and is silent, so none can come: the connection cannot follow its socket. */
    NoUsablePath,

    /** An optional want with no spare id in hand, or behind a landing: nothing moves and nothing waits. */
    Skipped,
}

/**
 * What a client's connection asks of its loop's sockets: loop work, and a no-op there for a ticket the loop no longer
 * holds.
 */
internal sealed interface SocketAsk {
    /**
     * A second socket where [wanted] says, named [ticket]; the loop answers naming [ticket], with the socket or a
     * refusal.
     */
    class OpenBeside(
        val ticket: SocketTicket,
        val wanted: MoveWanted,
    ) : SocketAsk

    /**
     * The second socket [ticket] names carries from now on, and the old one is read, never written, for [drain]: what the
     * peer had in flight to it still arrives.
     */
    class Promote(
        val ticket: SocketTicket,
        val drain: Span,
    ) : SocketAsk

    /** The second socket [ticket] names is closed. */
    class CloseSecond(
        val ticket: SocketTicket,
    ) : SocketAsk
}

/** Whether a move's socket was asked of the loop, or waits for a landing to be promoted or lost first. */
internal enum class Opening { Asked, AfterLanding }

/**
 * Where a client's socket is wanted, and whether it may go yet. It goes through [open], which asks for a second socket
 * on an address and a port of its own, on a network assumed to have the given round trip, or answers that a landing
 * must end first. Inside the connection only.
 */
@Confined
internal class MoveHold(
    private val q: QuicheConnRef,
    private val ears: PeerHearing,
    private val open: (Nanos, MoveWanted) -> Opening,
) {
    var held: HeldMove = HeldMove.None
        private set

    /**
     * The socket is wanted where [wanted] says. It moves now when the path from there can be probed, or when the peer
     * forbade migration, which the move then answers. With no spare id it waits where it is: the peer sends the id
     * there, and could not reach a socket that left. A silent peer can send none, and the move is final.
     */
    fun want(
        now: Nanos,
        wanted: MoveWanted,
    ): Want {
        when (q.api.connPeerMigrationPermission(q.handle)) {
            is PeerMigrationPermission.Permitted -> Unit
            is PeerMigrationPermission.Forbidden, is PeerMigrationPermission.NotYetNegotiated -> return moveNow(now, wanted)
        }
        if (q.api.connAvailableDcids(q.handle) > 0L) return moveNow(now, wanted)
        when (wanted.need) {
            Need.Optional -> return Want.Skipped
            Need.Required -> Unit
        }
        return when (ears.judge(now)) {
            is Hearing.Dark -> {
                held = HeldMove.None
                Want.NoUsablePath
            }
            is Hearing.Alive -> {
                held = HeldMove.Waiting(wanted, ears.darkAt())
                Want.Waiting
            }
        }
    }

    /** The standby link was let go: a socket waiting to move onto it waits no more. */
    fun unpinned() {
        when (val h = held) {
            is HeldMove.None -> Unit
            is HeldMove.Waiting ->
                when (h.wanted.pin) {
                    is SocketPin.Default -> Unit
                    is SocketPin.Network -> held = HeldMove.None
                }
        }
    }

    /**
     * The socket moves where [wanted] says now; a required want in place of any that waited, and while a landing stands
     * it waits as for a spare id, and moves at the first [step] after the landing ended. An optional want leaves a
     * waiting one waiting, and behind a landing is skipped.
     */
    fun moveNow(
        now: Nanos,
        wanted: MoveWanted,
    ): Want {
        when (wanted.need) {
            Need.Required -> held = HeldMove.None
            Need.Optional -> Unit
        }
        return when (open(now, wanted)) {
            Opening.Asked -> Want.Moving
            Opening.AfterLanding ->
                when (wanted.need) {
                    Need.Optional -> Want.Skipped
                    Need.Required -> Want.Waiting.also { held = HeldMove.Waiting(wanted, ears.darkAt()) }
                }
        }
    }

    /**
     * A waiting socket moves once the peer's spare id came; what arrives meanwhile shows the peer can still send one,
     * and silence until [HeldMove.Waiting.darkAt] makes the move final ([PathStep.NoUsablePath]).
     */
    fun step(now: Nanos): PathStep {
        val waiting =
            when (val h = held) {
                is HeldMove.None -> return PathStep.Steady
                is HeldMove.Waiting -> h
            }
        if (q.api.connAvailableDcids(q.handle) > 0L) {
            moveNow(now, waiting.wanted.unnamed())
            return PathStep.Steady
        }
        return when (ears.observe(now)) {
            Observed.Renewed -> {
                held = HeldMove.Waiting(waiting.wanted, ears.darkAt())
                PathStep.Steady
            }
            Observed.Unchanged ->
                if (now.value < waiting.darkAt.value) {
                    PathStep.Steady
                } else {
                    held = HeldMove.None
                    PathStep.NoUsablePath
                }
        }
    }

    /** Offers the time a waiting move turns final; nothing when none waits. */
    fun offerWake(sink: WakeSink) =
        when (val h = held) {
            is HeldMove.Waiting -> sink.offer(h.darkAt)
            is HeldMove.None -> Unit
        }
}
