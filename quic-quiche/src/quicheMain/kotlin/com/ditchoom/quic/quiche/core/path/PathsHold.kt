package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.SingleOwner
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.quiche.PeerMigrationPermission
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.sameNetwork
import com.ditchoom.transport.network.IntoVpn

/**
 * Where a client's socket is wanted: [bind]'s address, on a network assumed to have a round trip of [prior], which the
 * edge names [network]; [NetworkId.Unidentified] when it cannot tell, and the loop takes the first a rehome names.
 * [named] is the network the monitor named at the reading that wanted it: a want under the same name is the same
 * want, whichever link turns out to carry the address. [pin] is how its socket opens: on the default route, or pinned
 * to a standby network. [need] says whether the connection must follow it, or only takes it when it costs nothing.
 */
internal class MoveWanted(
    val bind: PeerKey,
    val prior: RttPrior,
    val network: NetworkId = NetworkId.Unidentified,
    val named: NetworkId = network,
    val pin: SocketPin = SocketPin.Default,
    val need: Need = Need.Required,
    val next: NextRung = NextRung.Same,
    /** Why the socket is wanted there: the route's address, or a socket on another network than the one named. */
    val asked: WantCause = WantCause.Route,
    /** What the connection knew of the path it leaves when the want was made. */
    val old: OldPath = OldPath.Answering,
)

/**
 * What the connection knew of the path it carries on when a want was made. [Dark] is a path that has carried nothing back
 * since a report or its own silence called it down: [Dark.arrivals] datagrams had reached the client then. It is a fact of
 * the connection (never a guess about the network), and a move made while it still holds needs no validation to carry data.
 */
internal sealed interface OldPath {
    /** The path answered, or nothing says it does not: it keeps carrying until the new one is validated. */
    data object Answering : OldPath

    class Dark(
        val arrivals: Long,
    ) : OldPath
}

/** What a report finds of the carrying path's network: reported down with no datagram since, or not. */
internal enum class Carrying { Alive, Dark }

/** Whether the path a want found [Dark] is still dead with [arrivals] datagrams reached in all: nothing came back since. */
internal fun OldPath.deadAt(arrivals: Long): Boolean =
    when (this) {
        is OldPath.Answering -> false
        is OldPath.Dark -> this.arrivals == arrivals
    }

/** This want, made when the connection knew its path as [old]. */
internal fun MoveWanted.seenAs(old: OldPath): MoveWanted = MoveWanted(bind, prior, network, named, pin, need, next, asked, old)

/** Why a client's socket is wanted where a [MoveWanted] says. */
internal enum class WantCause {
    /** The route to the peer leaves from there, or a silent path asks for a fresh port. */
    Route,

    /** The socket's address is on another network than the one the socket was opened on: the same address, on a port of its own. */
    Reopen,
}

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
     * The path it is on works: the move is asked once a spare id is in hand, and one that cannot be made leaves the connection where it is.
     */
    Optional,

    /**
     * [Optional], asked now or not at all, and only if the new path answers its first challenge before an answer would be late on the one the
     * connection is on ([SilenceThreshold.late]): a way back off the standby link onto a link that answers badly would be
     * left again at the next late answer.
     */
    Prompt,

    /**
     * [Prompt], and only if the new path is better ([IntoVpn.isBetter]), unless the one the connection is on stopped answering meanwhile: the way into a VPN
     * that came up beside a path which works.
     */
    Better,

    /** [Optional], and only opened: the path is there before it is needed, and the connection stays where it is ([Ready]). */
    Ahead,
}

/**
 * Whether a client's socket waits to move. The path from a new address needs a spare destination id, which the peer
 * sends to the address the socket is on; a socket that left it before the id came could never receive one. A client
 * moves only once its handshake is confirmed (RFC 9000 §9).
 */
@SingleOwner(owner = "path/PathsState.kt")
internal sealed interface HeldMove {
    data object None : HeldMove

    /** The socket is wanted where [wanted] says before the handshake is confirmed: asked once it is. */
    class Unconfirmed(
        val wanted: MoveWanted,
    ) : HeldMove

    /**
     * The socket is wanted where [wanted] says and waits for a spare id, or for a landing to end; with no spare id the
     * move is final once [darkAt] passes in silence.
     */
    class Waiting(
        val wanted: MoveWanted,
        val darkAt: Nanos,
    ) : HeldMove

    /**
     * As [Waiting], while no socket carries: no id can come until an attempt already made answers, so nothing is final here and only the
     * idle timeout bounds the wait. Or an optional want that waits for an id, or behind a landing: the path it is on works.
     * Asked at the serve that finds an id.
     */
    class Kept(
        val wanted: MoveWanted,
    ) : HeldMove
}

/** Whether a move already open goes where a new want says. */
internal enum class Served { Already, Not }

/** Whether this want goes where [other] does: the same address, whatever the port, under the same named network and pin. */
internal fun MoveWanted.serves(other: MoveWanted): Served =
    if (bind.sameAddress(other.bind) && named.sameNetwork(other.named) && pin.sameAs(other.pin)) Served.Already else Served.Not

/** Whether the route coming back to a client's socket took a move back. */
internal enum class CameBack { GaveUp, Nothing }

/** Whether a want goes somewhere else on the default route than where its socket is. */
internal enum class Elsewhere { Yes, No }

/**
 * Whether this want goes elsewhere on the default route than [home], where the route leaves from and the socket is. A fresh port at home does
 * not, nor does a standby link's: a silence asks for those, not the route.
 */
internal fun MoveWanted.elsewhere(home: MoveWanted): Elsewhere {
    if (pin is SocketPin.Network) return Elsewhere.No
    val there = bind.sameAddress(home.bind) && (named.sameNetwork(home.named) || named == NetworkId.Unidentified)
    return if (there) Elsewhere.No else Elsewhere.Yes
}

/** Whether a move waits for what only the peer can send, and is final without it. */
internal enum class Waits { No, ForThePeer }

/** Whether a want that cannot be asked now is kept until it can. */
private enum class Unasked { Kept, LetPass }

/**
 * A required want is kept, and so is one for a socket on another network under the address the client has: the route does not say that again.
 * The way into a VPN takes the place of a want held for a network beside it, where nothing opens any more. The way off a standby link is asked
 * again on its own schedule.
 */
private fun MoveWanted.unasked(): Unasked =
    when (need) {
        Need.Required, Need.Optional, Need.Better -> Unasked.Kept
        Need.Prompt, Need.Ahead -> Unasked.LetPass
    }

/** Whether a socket bound to this key already serves [wanted]: on its address, whatever the port or network. */
internal fun PeerKey.carries(wanted: MoveWanted): Served = if (sameAddress(wanted.bind)) Served.Already else Served.Not

/** Whether this pin and [other] route the same way: both by the default route, or both pinned to one network. */
internal fun SocketPin.sameAs(other: SocketPin): Boolean =
    when (this) {
        is SocketPin.Default -> other is SocketPin.Default
        is SocketPin.Network -> other is SocketPin.Network && other.id == id
    }

/** Whether this key and [other] name one address, whatever their ports. */
internal fun PeerKey.sameAddress(other: PeerKey): Boolean = family == other.family && hi == other.hi && lo == other.lo

/**
 * This want, asked later than the reading that named its network (a later rung, a move released after waiting): the
 * network may have changed since, so it names none, and the loop takes the one the next rehome names. A pinned want
 * keeps its network: the pin names it.
 */
internal fun MoveWanted.unnamed(): MoveWanted =
    when (pin) {
        is SocketPin.Default -> MoveWanted(bind, prior, NetworkId.Unidentified, named, need = need, asked = asked, old = old)
        is SocketPin.Network -> this
    }

/**
 * Where a client's socket is wanted, and whether it may go yet. It goes through [open], which asks for a second socket
 * on an address and a port of its own, on a network assumed to have the given round trip, or answers that a landing
 * must end first. Inside the connection only.
 */
@Confined
internal class MoveHold(
    private val facts: PathFacts,
    private val ears: PeerHearing,
    private val state: PathState,
    private val open: (Nanos, MoveWanted) -> Opening,
) {
    private var held: HeldMove
        get() = state.held
        set(value) = state.holds(value)

    /**
     * The socket is wanted where [wanted] says, the handshake's [gate] as it stands. A want the socket the connection is
     * [settled] on already serves drops one held until the handshake is confirmed: the route came back. When the peer
     * forbade migration it moves now, which the move then answers. Before the handshake is confirmed a required want is
     * held until it is, as is an optional one that is kept ([unasked]); any other is
     * skipped. Once confirmed it moves now when the path from there can be probed; with no spare id it waits where it
     * is: the peer sends the id there, and could not reach a socket that left. A silent peer can send none, and the
     * move is final.
     */
    fun want(
        now: Nanos,
        wanted: MoveWanted,
        gate: MoveGate,
        settled: Served,
    ): Want {
        when (held) {
            is HeldMove.Unconfirmed -> if (settled == Served.Already) return Want.Skipped.also { held = HeldMove.None }
            is HeldMove.None, is HeldMove.Waiting, is HeldMove.Kept -> Unit
        }
        when (facts.permission()) {
            is PeerMigrationPermission.Forbidden -> return moveNow(now, wanted)
            is PeerMigrationPermission.Permitted, is PeerMigrationPermission.NotYetNegotiated ->
                when (gate) {
                    MoveGate.Shut -> return untilConfirmed(wanted)
                    MoveGate.Open -> Unit
                }
        }
        if (facts.spareIds() > 0L) return moveNow(now, wanted)
        when (wanted.need) {
            Need.Optional, Need.Prompt, Need.Better, Need.Ahead ->
                return when (wanted.unasked()) {
                    Unasked.Kept -> Want.Waiting.also { held = HeldMove.Kept(wanted) }
                    Unasked.LetPass -> Want.Skipped
                }
            Need.Required -> Unit
        }
        when (state.socket) {
            is CarryingSocket.Open -> Unit
            is CarryingSocket.Gone -> return Want.Waiting.also { held = HeldMove.Kept(wanted) }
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

    /** [wanted] is held until the handshake is confirmed, in place of any held, if it is one to keep ([unasked]). */
    private fun untilConfirmed(wanted: MoveWanted): Want =
        when (wanted.unasked()) {
            Unasked.LetPass -> Want.Skipped
            Unasked.Kept -> Want.Unconfirmed.also { held = HeldMove.Unconfirmed(wanted) }
        }

    /** The standby link was let go: a socket waiting to move onto it waits no more. */
    fun unpinned() {
        val wanted =
            when (val h = held) {
                is HeldMove.None -> return
                is HeldMove.Unconfirmed -> h.wanted
                is HeldMove.Waiting -> h.wanted
                is HeldMove.Kept -> h.wanted
            }
        when (wanted.pin) {
            is SocketPin.Default -> Unit
            is SocketPin.Network -> held = HeldMove.None
        }
    }

    /** The connection settled where [landing] went: a want kept that this already serves is dropped. */
    fun landed(landing: Move.Landing) {
        when (val h = held) {
            is HeldMove.Kept -> if (landing.to.key.carries(h.wanted) == Served.Already) held = HeldMove.None
            is HeldMove.None, is HeldMove.Unconfirmed, is HeldMove.Waiting -> Unit
        }
    }

    /** The route is where [home] says, and the socket is there: a want held for anywhere else is dropped. */
    fun stays(home: MoveWanted): CameBack {
        val wanted =
            when (val h = held) {
                is HeldMove.None -> return CameBack.Nothing
                is HeldMove.Unconfirmed -> h.wanted
                is HeldMove.Waiting -> h.wanted
                is HeldMove.Kept -> h.wanted
            }
        if (wanted.elsewhere(home) == Elsewhere.No) return CameBack.Nothing
        held = HeldMove.None
        return CameBack.GaveUp
    }

    /**
     * The socket moves where [wanted] says now; a required want in place of any that waited, and while a landing stands
     * it waits as for a spare id, and moves at the first [step] after the landing ended. An optional want leaves a
     * waiting one waiting, and behind a landing is skipped, unless it is one to keep ([unasked]).
     */
    fun moveNow(
        now: Nanos,
        wanted: MoveWanted,
    ): Want {
        when (wanted.unasked()) {
            Unasked.Kept -> held = HeldMove.None
            Unasked.LetPass -> Unit
        }
        return when (open(now, wanted)) {
            Opening.Asked -> Want.Moving
            Opening.AfterLanding ->
                when (wanted.need) {
                    Need.Optional, Need.Prompt, Need.Better, Need.Ahead ->
                        when (wanted.unasked()) {
                            Unasked.Kept -> Want.Waiting.also { held = HeldMove.Kept(wanted) }
                            Unasked.LetPass -> Want.Skipped
                        }
                    Need.Required -> Want.Waiting.also { held = HeldMove.Waiting(wanted, ears.darkAt()) }
                }
        }
    }

    /**
     * A want held until the handshake is confirmed is asked, once, at the first step with [gate] open. A waiting socket
     * moves once the peer's spare id came; what arrives meanwhile shows the peer can still send one, and silence until
     * [HeldMove.Waiting.darkAt] makes the move final ([PathStep.NoUsablePath]).
     */
    fun step(
        now: Nanos,
        gate: MoveGate,
    ): PathStep {
        val waiting =
            when (val h = held) {
                is HeldMove.None -> return PathStep.Steady
                is HeldMove.Unconfirmed -> return confirmed(now, h, gate)
                is HeldMove.Kept -> {
                    if (facts.spareIds() > 0L) moveNow(now, h.wanted.unnamed())
                    return PathStep.Steady
                }
                is HeldMove.Waiting -> h
            }
        if (facts.spareIds() > 0L) {
            moveNow(now, waiting.wanted.unnamed())
            return PathStep.Steady
        }
        when (state.socket) {
            is CarryingSocket.Open -> Unit
            is CarryingSocket.Gone -> return PathStep.Steady.also { held = HeldMove.Kept(waiting.wanted) }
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

    /** The want [unconfirmed] held is asked at [now] once [gate] opens, as any want then is; until then it stays held. */
    private fun confirmed(
        now: Nanos,
        unconfirmed: HeldMove.Unconfirmed,
        gate: MoveGate,
    ): PathStep {
        when (gate) {
            MoveGate.Shut -> return PathStep.Steady
            MoveGate.Open -> held = HeldMove.None
        }
        // Nothing is held now, so whether the settled socket serves the want changes nothing.
        return when (want(now, unconfirmed.wanted.unnamed(), gate, Served.Not)) {
            Want.NoUsablePath -> PathStep.NoUsablePath
            Want.Moving, Want.Waiting, Want.Unconfirmed, Want.Skipped -> PathStep.Steady
        }
    }

    /** Nobody listened for a while: a move that waits for an id of the peer's waits its whole time again, and the peer is to be asked. */
    fun unattended(): Waits =
        when (val h = held) {
            is HeldMove.Waiting -> Waits.ForThePeer.also { held = HeldMove.Waiting(h.wanted, ears.darkAt()) }
            is HeldMove.None, is HeldMove.Unconfirmed, is HeldMove.Kept -> Waits.No
        }

    /** Offers the time a waiting move turns final; nothing when none waits, nor for a confirmation, which a datagram brings. */
    fun offerWake(sink: WakeSink) =
        when (val h = held) {
            is HeldMove.Waiting -> sink.offer(h.darkAt)
            is HeldMove.None, is HeldMove.Unconfirmed, is HeldMove.Kept -> Unit
        }
}
