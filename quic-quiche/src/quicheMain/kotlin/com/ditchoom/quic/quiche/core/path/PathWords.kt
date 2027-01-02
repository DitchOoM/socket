package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.PathFailure
import com.ditchoom.quic.quiche.PeerMigrationPermission
import com.ditchoom.quic.quiche.QUICHE_ERR_OUT_OF_IDENTIFIERS
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.LeftEnd
import com.ditchoom.quic.quiche.core.udp.LeftSocket
import com.ditchoom.quic.quiche.core.udp.MoveRefusal
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketTicket

// The words of a client's path machine ([ClientMachine]): what happened, what is to be done, and what it may read.

/** What happened to a client's paths. The time it happened at comes with it ([ClientMachine.on]). */
internal sealed interface PathEvent {
    /** The system said [change] of the network. A hint: it closes nothing and ends nothing. */
    class Reported(
        val change: NetworkChange,
    ) : PathEvent

    /** The route to the peer leaves from elsewhere: the socket is wanted where [wanted] says. */
    class Wanted(
        val wanted: MoveWanted,
    ) : PathEvent

    /** The socket's address is on another network than the socket: one of its own is wanted there ([WantCause.Reopen]). */
    class WantedAnew(
        val wanted: MoveWanted,
    ) : PathEvent

    /** The route to the peer leaves from where the socket [ticket] is, as [home] says. */
    class RouteHome(
        val ticket: SocketTicket,
        val home: MoveWanted,
    ) : PathEvent

    /** The path was read silent, or its answer late, and [wanted] is where another socket could go. */
    class NotAnswering(
        val wanted: MoveWanted,
    ) : PathEvent

    /** A path where [wanted] says is to be open before it is needed, where both ends hold several. */
    class Ahead(
        val wanted: MoveWanted,
    ) : PathEvent

    /** The standby link was let go. */
    data object StandbyLetGo : PathEvent

    /** The loop opened the socket [ticket], which leaves from [local] over a network assumed [prior]. */
    class Opened(
        val ticket: SocketTicket,
        val local: PeerKey,
        val prior: RttPrior,
    ) : PathEvent

    /** The loop opened no socket [ticket], as [why] says. */
    class NotOpened(
        val ticket: SocketTicket,
        val why: MoveRefusal,
    ) : PathEvent

    /** The loop writes to the socket [ticket] from now on. */
    class Promoted(
        val ticket: SocketTicket,
    ) : PathEvent

    /** The loop lost the socket [ticket], which stood beside the carrying one. */
    class BesideLost(
        val ticket: SocketTicket,
    ) : PathEvent

    /** The loop closed the socket a landing left, as [why] says. */
    class LeftClosed(
        val why: LeftEnd,
    ) : PathEvent

    /** The carrying socket failed for good, as [fault] says: a send or a read of it was refused, or the system took it. */
    class SocketGone(
        val fault: SocketFault,
    ) : PathEvent

    /**
     * The carrying socket took nothing for a while, and takes datagrams again: the system moves what it held, which on a phone is the radio
     * carrying once more. A sign, as the system's word is, and of no more weight.
     */
    data object RoomAgain : PathEvent

    /** The handshake completed. */
    data object Established : PathEvent

    /**
     * The connection was not served for a while when something of it was due: its process was stopped, or its loop held back. Nobody asked and
     * nobody listened meanwhile, so that time says nothing of a path.
     */
    data object Unattended : PathEvent

    /** quiche's own timer ran. */
    data object TimerRan : PathEvent

    /** The connection is served: whatever fell due by now is looked at. */
    data object Served : PathEvent
}

/** Where the connection stands, as far as its paths ask. */
internal enum class PathStage {
    /** The handshake is not confirmed: no path is asked and nothing moves (RFC 9000 §9). */
    Unconfirmed,

    Confirmed,

    /** Past the close point: no socket is asked for, nothing is asked, and nothing moves by its own will. */
    Closing,
}

internal fun PathStage.gate(): MoveGate =
    when (this) {
        PathStage.Confirmed -> MoveGate.Open
        PathStage.Unconfirmed, PathStage.Closing -> MoveGate.Shut
    }

/** What a client's path machine has done. */
internal sealed interface PathCommand {
    /** What [PathHands] do. */
    sealed interface OfHands : PathCommand

    /** Of quiche. A path is named by the local end it leaves from. */
    sealed interface OfQuiche : OfHands

    /** The path from [end], asked for as [need] says, is asked one question (PATH_CHALLENGE); a path not known yet is made. Answered Done or [PathAnswer.Refused]. */
    class Ask(
        val end: PathEnd,
        val need: Need,
    ) : OfQuiche

    /** The path from [end] carries the connection from now on. Answered Done or [PathAnswer.Refused]. */
    class Carry(
        val end: PathEnd,
    ) : OfQuiche

    /** What the path from [end] had in flight is sent again on the one that carries. */
    class Resend(
        val end: PathEnd,
    ) : OfQuiche

    /** The connection id the path from [end] uses is retired. */
    class Retire(
        val end: PathEnd,
    ) : OfQuiche

    /** The path from [end] is left: only what still arrives there is read. */
    class Leave(
        val end: PathEnd,
    ) : OfQuiche

    /** Both ends agreed on several paths: from now on each is opened, taken and abandoned by its id. Refused where the connection's memory has no address. */
    data object HoldSeveral : OfQuiche

    /** The path from [end] stays open beside the one that carries, and the peer is told to use it only without another (RFC 10069 section 3.3). */
    class Keep(
        val end: PathEnd,
    ) : OfQuiche

    /** The peer holds the ids a move needs, one pushed out if [turn] allows. */
    enum class SupplyIds(
        val turn: PushTurn,
    ) : OfQuiche {
        AndPushOut(PushTurn.Allowed),
        Only(PushTurn.Held),
    }

    /** The first ids are given to the peer. */
    data object FirstIds : OfQuiche

    /** The ids the peer retired are replaced. */
    data object ReplaceIds : OfQuiche

    /** A path under test was given up unanswered: the peer may hold the id it was opened with. */
    data object IdUnseen : OfQuiche

    /** One packet that the peer must acknowledge, on the path that carries. */
    data object Ping : OfQuiche

    /** Of the connection the paths belong to. */
    sealed interface OfConnection : PathCommand

    /** What quiche has to send leaves in this turn. */
    data object Write : OfConnection

    /** quiche sends its probes at once and not at its next timer. */
    data object Probe : OfConnection

    /** The flight records [mark]. */
    class Mark(
        val mark: PathMark,
    ) : OfConnection

    /** The flight records what the last push-out of an id came to. */
    data object MarkPush : OfConnection

    /** The flight records what the system said. */
    class MarkReport(
        val change: NetworkChange,
    ) : OfConnection

    /** The application's observer hears that a path was not taken. */
    class TellFailed(
        val why: PathFailure,
    ) : OfConnection

    /** The application's observer hears that another path carries. */
    data object TellMoved : OfConnection

    /** The application hears that the peer has not answered for [silentFor] on the path from [local]. */
    class TellSilent(
        val local: PeerKey,
        val silentFor: Span,
    ) : OfConnection

    /** The application hears that the peer answers again. */
    data object TellAnswering : OfConnection
}

/**
 * What a client's machine asks of its loop's sockets: loop work, and a no-op there for a ticket the loop no longer
 * holds.
 */
internal sealed interface SocketAsk : PathCommand.OfHands {
    /**
     * A socket where [wanted] says, beside the carrying one, named [ticket]; the loop answers naming [ticket], with the socket or a
     * refusal.
     */
    class OpenBeside(
        val ticket: SocketTicket,
        val wanted: MoveWanted,
    ) : SocketAsk

    /**
     * The socket [ticket] names carries from now on, and the old one is as [left] says: read, never written, until an event ends
     * it, or open with its path. What the peer had in flight to it still arrives, however long the peer takes to follow the move. A stock quiche
     * peer never resends what it sent toward an address that disappeared, so no clock may close it.
     */
    class Promote(
        val ticket: SocketTicket,
        val left: LeftSocket = LeftSocket.ReadOnly,
    ) : SocketAsk

    /** The socket [ticket] names, opened for a move, stays open beside the carrying one without one. */
    class KeepBeside(
        val ticket: SocketTicket,
    ) : SocketAsk

    /** The socket [ticket] names, which does not carry, is closed. */
    class CloseBeside(
        val ticket: SocketTicket,
    ) : SocketAsk
}

/** What came of a [PathCommand]. */
internal sealed interface PathAnswer {
    data object Done : PathAnswer

    /** quiche refused, with [code]. */
    class Refused(
        val code: Int,
    ) : PathAnswer {
        /** Whether the peer has given no spare connection id, and not another reason that may pass. */
        val noSpareId: Boolean get() = code == QUICHE_ERR_OUT_OF_IDENTIFIERS
    }
}

/** Who carries out what the machine says of quiche and of the sockets, at once and in the order it was said. */
internal interface PathHands {
    fun run(command: PathCommand.OfHands): PathAnswer

    /** The loop's socket [ticket] at [local], over a network assumed [prior], is the end of a path from now on, until [PathCommand.Leave]. */
    fun take(
        ticket: SocketTicket,
        local: PeerKey,
        prior: RttPrior,
    ): PathEnd
}

/** What a client's machine reads of quiche, asked only where a decision needs it: reading it all at each serve would allocate. */
internal interface PathFacts {
    /** The connection ids of the peer's that no path uses. */
    fun spareIds(): Long

    /** How many paths can be opened beside the one that carries, asked only where several are held. */
    fun openable(): Long = 0L

    /** Whether both ends hold several paths. The other answers here are the same either way. */
    fun agreed(): Agreed = Agreed.OnePath

    /** How the path from [end] stands, asked only where several are held. */
    fun standing(end: PathEnd): EndStanding = EndStanding.Gone

    /** Whether the peer allows a move. */
    fun permission(): PeerMigrationPermission

    /** The base PTO of the path that carries, in nanoseconds. */
    fun basePto(): Long

    /** The timers of a validation that begins at now with a question to a path asked at [pace] before. */
    fun cadence(
        now: Nanos,
        pace: Pace,
    ): Cadence

    /** What quiche asked the path under test, and what came back on it. */
    fun questions(): Questions

    /** What quiche says of the path from [end] since it was last asked: each thing once. */
    fun verdict(end: PathEnd): PathVerdict

    /** The path that carries, and how many of its timers expired unanswered. */
    fun activeProbes(): ActiveProbes

    /** The round trip of the path that carries, in nanoseconds, or [com.ditchoom.quic.quiche.NO_RTT_NANOS]. */
    fun activeRttNanos(): Long

    fun peerTerms(): PeerTerms

    /** Monotonic: the bytes of our packets the peer acknowledged, on all paths together. */
    fun ackedBytes(): Long

    /** The number the next packet of the path that carries gets. */
    fun nextPacket(): Long

    /** One past the largest packet of the path that carries the peer acknowledged: past a [nextPacket] of before, it answered what was sent since. */
    fun answeredTo(): Long
}

/** The connection a client's paths belong to: where it stands, what was handed over so far, and what it does for its paths. */
internal interface PathHome {
    val stage: PathStage

    /** Monotonic: hand-offs of the application's data that the peer must acknowledge. */
    val dataHanded: Long

    /** Writes that wait for room. */
    val writesWaiting: Int

    /** Monotonic: the keep-alive's pings. */
    val pings: Long

    /** Reads that wait. */
    val readsWaiting: Int

    /** Monotonic: arrivals handed up to a reader. */
    val handedUp: Long

    /** Does [command] at [now]. */
    fun run(
        now: Nanos,
        command: PathCommand.OfConnection,
    )
}

/** Whether the connection goes on after an event. */
internal sealed interface PathOutcome {
    data object GoesOn : PathOutcome

    /** No path can carry it any more: it ends with [end]. Always the last thing an event comes to. */
    class Ends(
        val end: ConnEnd,
    ) : PathOutcome
}

/** At [now] what quiche has to send leaves, its probes with it. */
internal fun PathHome.probes(now: Nanos) {
    run(now, PathCommand.Write)
    run(now, PathCommand.Probe)
}

/** Another path carries from [now] on: the flight and the observer are told, and what the old one lost is resent there at once. */
internal fun PathHome.migrated(now: Nanos) {
    run(now, PathCommand.Write)
    marks(now, PathMark.Migrated)
    run(now, PathCommand.TellMoved)
    run(now, PathCommand.Probe)
}

internal fun PathHome.marks(
    now: Nanos,
    mark: PathMark,
) = run(now, PathCommand.Mark(mark))
