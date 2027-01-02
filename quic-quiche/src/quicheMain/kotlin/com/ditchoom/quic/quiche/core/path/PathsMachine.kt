@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: every decision of a client's paths starts here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.PathFailure
import com.ditchoom.quic.quiche.PathPlace
import com.ditchoom.quic.quiche.PeerMigrationPermission
import com.ditchoom.quic.quiche.QuicPathStats
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.PeerAddress
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.transport.network.Spread

/**
 * Every decision about the paths of a client's connection: one [PathEvent] in ([on]), its [PathCommand]s out. It has no socket, no clock
 * and no quiche: the time comes with the event, what it must know of quiche through [facts], and what it wants done goes to the hands
 * that do it, which answer at once.
 *
 * A move is made before it breaks: the new socket opens beside the carrying one and its path is asked (RFC 9000 §8.2) with datagrams of at
 * most 1200 bytes; once it answers, it carries, and the connection settles there when the loop says it promoted the socket. A move
 * refused, lost or failing while the old path answers ends with the connection where it was; a socket lost before its promotion takes the
 * connection back to the old path. What the system says is a hint: it makes a question leave sooner, and never ends or closes anything.
 */
@Confined
internal class ClientMachine(
    first: PathEnd,
    private val facts: PathFacts,
    hands: PathHands,
    val silence: PathSilence,
    val network: NetworkWatch,
    spread: Spread,
    home: SocketPin = SocketPin.Default,
) {
    private val state = PathState(Move.Settled(first), home)
    private val acts = PathActs(hands)
    private val ears = PeerHearing(facts)

    /** Whether a datagram that came on the path under test is with quiche, which has not said yet whether it is the peer's. */
    private var tested = Tested.Quiet

    /** Where the socket is wanted, and whether it waits to move there. */
    private val hold = MoveHold(facts, ears, state, ::open)
    private val rebinds =
        Rebinds(facts, silence, state, hold, spread, acts) {
            when (val now = state.move) {
                is Move.Unfinished -> state.stands(Move.Settled(acts.abandon(now)))
                is Move.Settled, is Move.Landing -> Unit
            }
        }
    private val validation = MoveValidation(facts, state, acts, ears, silence, spread) { rebinds.another() }
    private val sockets = SocketAnswers(facts, state, acts, ears, silence, network, hold, rebinds, validation)

    private enum class Tested { Quiet, Fed }

    private val answers = AnswersTold(silence)

    /** The end the connection carries on. */
    val carrying: PathEnd get() = state.move.carrying()

    /** The end of the other socket a move holds open, or the carrying one when it holds none. */
    val second: PathEnd get() = state.move.second()

    /** The datagrams that reached the client in all. */
    val arrivals: Long get() = ears.arrivals()

    /** Whether quiche writes on another path than the carrying one too. */
    fun apart(): Boolean =
        when (state.move) {
            is Move.Settled, is Move.Asked -> state.several.apart()
            is Move.Probing, is Move.Stranded, is Move.Landing -> true
        }

    /** The end of the path kept open beside the one that carries, or the one that carries where none is. */
    val spare: PathEnd get() = state.several.endOr(carrying)

    /** What the connection does with quiche's [path], the socket that carries being on [network]. */
    fun placeOf(
        path: QuicPathStats,
        network: NetworkId,
    ): PathPlace = state.move.placeOf(path, network, state.several.kept()) { facts.standing(it) == EndStanding.Works }

    /** Whether a second path is open that works: what takes over in the moment the one that carries is silent. */
    fun spareWorks(): Boolean = state.several.keepsOneThatWorks(facts)

    /** Whether the path that carries is proven ([Move.address]). */
    fun address(): PeerAddress = state.move.address()

    fun window(full: Window): Window = state.move.window(full)

    /**
     * What happened at [now], and what follows from it: done by the hands and by [home] before this returns, except the connection's end,
     * which is the caller's to make. The two things that come with each datagram are [arrived] and [read].
     */
    fun on(
        now: Nanos,
        event: PathEvent,
        home: PathHome,
    ): PathOutcome =
        handled(now, event, home).also {
            state.rest()
            answers.tell(now, this, home)
        }

    private fun handled(
        now: Nanos,
        event: PathEvent,
        home: PathHome,
    ): PathOutcome =
        when (event) {
            is PathEvent.Served -> served(now, home)
            is PathEvent.Unattended -> goesOn { unattended(now, home) }
            is PathEvent.TimerRan -> goesOn { silence.sample(now) }
            is PathEvent.Reported -> goesOn { reported(now, event.change, home) }
            is PathEvent.Wanted -> if (closing(home)) PathOutcome.GoesOn else wanted(now, event.wanted, home)
            is PathEvent.WantedAnew -> goesOn { if (!closing(home)) wantedAnew(now, event.wanted, home) }
            is PathEvent.RouteHome -> if (closing(home)) PathOutcome.GoesOn else routeHome(now, event, home)
            is PathEvent.NotAnswering ->
                goesOn {
                    state.radioIsOn(event.wanted.pin)
                    if (!closing(home)) mark(now, rebinds.asked(now, event.wanted, home.stage.gate()), home)
                }
            is PathEvent.Ahead -> goesOn { if (!closing(home)) state.several.ready(now, event.wanted) }
            is PathEvent.StandbyLetGo -> goesOn { standbyLetGo(now, home) }
            is PathEvent.Opened -> sockets.opened(now, event, home)
            is PathEvent.NotOpened -> sockets.notOpened(now, event, home)
            is PathEvent.Promoted -> goesOn { sockets.promoted(now, event.ticket, home) }
            is PathEvent.BesideLost -> sockets.besideLost(now, event.ticket, home)
            is PathEvent.LeftClosed -> goesOn { home.marks(now, event.why.mark()) }
            is PathEvent.RoomAgain -> goesOn { state.stands(state.move.paced { it.reported(now) }) }
            is PathEvent.SocketGone -> sockets.gone(now, event, home)
            is PathEvent.Established ->
                goesOn {
                    acts.said(PathCommand.FirstIds)
                    if (facts.agreed() == Agreed.Several && acts.holdSeveral() is PathAnswer.Done) {
                        state.holds(SeveralPaths(facts, state, acts, silence))
                    }
                    silence.baseline()
                }
        }

    /** A datagram arrived at [now] on the socket [on] names: answers the socket of the end quiche is told that it came to. */
    fun arrived(
        now: Nanos,
        on: SocketTicket,
    ): SocketTicket {
        ears.arrived()
        val move = state.move
        if (move.readOn(on) == ReadOn.Second) {
            if (move is Move.Probing || move is Move.Stranded) tested = Tested.Fed
            return on
        }
        val carrying = move.carrying().socket
        // The second socket of a move without an id has no path yet: what comes there is read on the one that carries, as an id may come so.
        if (carrying != on) return if (move.second().socket == on) carrying else on
        state.heard()
        silence.answered(now)
        if (move is Move.Landing) tested = Tested.Fed
        return on
    }

    /**
     * Quiche read the datagram [arrived] was told of: a packet of the peer's on the path under test shows that it carries, and it is
     * asked at the first pace again. Quiche's count is asked, as anybody can send a datagram there. Whether the peer hears us too on the path
     * that carries, quiche knows only from here.
     */
    fun read() {
        silence.read(acks())
        if (tested == Tested.Quiet) return
        tested = Tested.Quiet
        state.stands(
            state.move.paced {
                when (it.hopes()) {
                    Hopes.High -> it
                    Hopes.Lower -> it.heard(facts.questions())
                }
            },
        )
    }

    /** Offers the time the next thing falls due, with [readers] reads waiting. */
    fun offerWake(
        sink: WakeSink,
        stage: PathStage,
        readers: Int,
    ) {
        if (holdTurn(stage) == HoldTurn.Runs) hold.offerWake(sink)
        when (stage) {
            PathStage.Unconfirmed, PathStage.Confirmed -> state.move.offerWake(sink)
            PathStage.Closing -> Unit
        }
        silence.offerWake(sink, readers)
        rebinds.offerWake(sink)
        if (stage == PathStage.Confirmed) state.several.offerWake(sink)
    }

    /** Nothing that has to be acknowledged is sent on a path that is only kept. */
    private fun acks(): Acks =
        when (state.move) {
            is Move.Settled, is Move.Asked -> Acks.OfThePath
            is Move.Probing, is Move.Stranded, is Move.Landing -> Acks.OfAnyPath
        }

    private inline fun goesOn(does: () -> Unit): PathOutcome {
        does()
        return PathOutcome.GoesOn
    }

    private fun closing(home: PathHome): Boolean = home.stage == PathStage.Closing

    /** The probes a report is owed, then the path's silence, then a rung that fell due, then the move: until the close point. */
    private fun served(
        now: Nanos,
        home: PathHome,
    ): PathOutcome {
        if (network.probesDue(now) == Probes.Leave) home.probes(now)
        watchSilence(now, home)
        when (home.stage) {
            PathStage.Unconfirmed, PathStage.Confirmed -> mark(now, rebinds.step(now, home.stage.gate()), home)
            PathStage.Closing -> rebinds.stop()
        }
        if (home.stage == PathStage.Confirmed) {
            tendSpare(now)
            waited(now, home)
        }
        val step = stepMove(now, home.stage)
        if (step != PathStep.Steady) home.run(now, PathCommand.Write)
        when (step) {
            PathStep.Steady -> Unit
            PathStep.NoUsablePath -> return PathOutcome.Ends(ConnEnd.NoUsablePath)
            PathStep.ProbeFailed -> {
                home.marks(now, PathMark.ProbeFailed)
                home.run(now, PathCommand.TellFailed(PathFailure.ValidationFailed))
            }
            PathStep.Abandoned -> {
                home.marks(now, PathMark.Abandoned)
                home.run(now, PathCommand.TellFailed(PathFailure.Abandoned))
            }
            PathStep.Challenged -> home.marks(now, PathMark.Challenged)
            PathStep.Kept -> home.marks(now, PathMark.KeptBeside)
            PathStep.Reprobed -> {
                home.marks(now, PathMark.Reprobed)
                home.run(now, PathCommand.MarkPush)
                home.run(now, PathCommand.Probe)
            }
            PathStep.Migrated -> home.migrated(now)
        }
        return PathOutcome.GoesOn
    }

    /** The path beside the one that carries: gone if the peer abandoned it, carrying from here if the peer abandoned that one, opened if it is due. */
    private fun tendSpare(now: Nanos) {
        val move = state.move
        if (move is Move.Settled) {
            when (val heir = state.several.heir(move.on)) {
                is Spare.None -> Unit
                is Spare.Kept -> return onto(now, move.on, heir, heir.toward)
            }
        }
        when (val ahead = state.several.step(now)) {
            is Ready.Nothing -> Unit
            is Ready.Wanted -> if (facts.permission() is PeerMigrationPermission.Permitted && facts.openable() > 0L) open(now, ahead.wanted)
        }
    }

    /** The path under test is asked soon if the application waits for it, which [home] knows, by [now]. */
    private fun waited(
        now: Nanos,
        home: PathHome,
    ) {
        val toward =
            when (val move = state.move) {
                is Move.Probing -> move.toward
                is Move.Stranded -> move.toward
                is Move.Settled, is Move.Asked, is Move.Landing -> return
            }
        when (state.several.waited(toward, home)) {
            Waited.No -> Unit
            Waited.Yes -> state.stands(state.move.paced { it.needed(now) })
        }
    }

    /** The connection goes from [from] to the path of [spare], which is proven: the next step of the move finds that, and has it carry. */
    private fun onto(
        now: Nanos,
        from: PathEnd,
        spare: Spare.Kept,
        toward: MoveWanted,
    ) {
        state.validating()
        state.stands(Move.Probing(from, spare.end, 0, facts.cadence(now, Pace.begins(now)), toward))
    }

    private fun stepMove(
        now: Nanos,
        stage: PathStage,
    ): PathStep {
        if (holdTurn(stage) == HoldTurn.Runs && hold.step(now, stage.gate()) == PathStep.NoUsablePath) return PathStep.NoUsablePath
        return when (stage) {
            PathStage.Unconfirmed, PathStage.Confirmed -> {
                val awaited = state.move is Move.Asked
                val step = validation.step(now)
                // An ask the loop never answered is given up: that is its answer.
                if (awaited && state.move !is Move.Asked) rebinds.answered(now)
                acts.said(PathCommand.ReplaceIds)
                step
            }
            PathStage.Closing -> PathStep.Steady
        }
    }

    /**
     * Whether a move held waiting may go, or wake the connection, now: not while a landing stands, whose end the move
     * waits for, nor once the connection is closing, when it asks for no socket.
     */
    private fun holdTurn(stage: PathStage): HoldTurn =
        when (state.move) {
            is Move.Landing -> HoldTurn.Rests
            is Move.Settled, is Move.Unfinished ->
                when (stage) {
                    PathStage.Unconfirmed, PathStage.Confirmed -> HoldTurn.Runs
                    PathStage.Closing -> HoldTurn.Rests
                }
        }

    /** What was asked before [now] is asked again before the path, or the peer that was to send an id, is judged by it. */
    private fun unattended(
        now: Nanos,
        home: PathHome,
    ) {
        silence.unattended()
        ears.unattended(now)
        validation.unattended(now)
        if (hold.unattended() == Waits.ForThePeer) home.probes(now)
    }

    /** What was handed over opens an owed answer, a verdict that fell due is declared, and a quiet path that a read waits on is asked. */
    private fun watchSilence(
        now: Nanos,
        home: PathHome,
    ) {
        silence.handed(now, home.dataHanded, home.pings)
        silence.verdict(now)
        silence.unreached(now, acks())
        when (silence.probe(now, home.readsWaiting, home.handedUp)) {
            ProbeStep.Rested -> Unit
            ProbeStep.Pinged -> {
                acts.said(PathCommand.Ping)
                home.run(now, PathCommand.Write)
                home.marks(now, PathMark.Pinged)
            }
        }
        when (silence.unrecorded()) {
            Unrecorded.None -> Unit
            Unrecorded.Silent -> home.marks(now, PathMark.Silent)
            Unrecorded.Answering -> home.marks(now, PathMark.Answering)
        }
    }

    /**
     * A usable network, another one or the same one back, has the connection probe at once, and an unfinished move followed afresh: the probes that
     * failed before say nothing of this network. Any other word that is not of a network gone may be the sign that a silent path carries
     * again, or a stale one: the path that carries is probed at once, and so is the one under test.
     */
    private fun reported(
        now: Nanos,
        change: NetworkChange,
        home: PathHome,
    ) {
        home.run(now, PathCommand.MarkReport(change))
        when (network.changed(change)) {
            NetworkStep.Nudge -> {
                if (network.reported(now) == Probes.Leave) home.probes(now)
                state.stands(state.move.onNewNetwork(now))
                renewed(now, Rebind.Same)
            }
            NetworkStep.Wait -> Unit
            NetworkStep.Probe -> {
                if (network.reported(now) == Probes.Leave) home.probes(now)
                state.stands(state.move.paced { it.reported(now) })
                when (state.socket) {
                    is CarryingSocket.Open -> Unit
                    is CarryingSocket.Gone -> rebinds.spoke(now)
                }
            }
        }
    }

    /** Network news at [now]: a rung owed starts again at its first wait, or at once while no socket carries. */
    private fun renewed(
        now: Nanos,
        bind: Rebind,
    ) = when (state.socket) {
        is CarryingSocket.Open -> rebinds.renewed(now, bind)
        is CarryingSocket.Gone -> rebinds.renewed(now, bind, first = Span(0L))
    }

    /**
     * It moves once the path from there can be asked. A want an open move already serves asks nothing: asking again would throw that move
     * away. Only a required want renews the ladder: an optional one, the way back from a standby link, leaves the rung it owes.
     */
    private fun wanted(
        now: Nanos,
        wanted: MoveWanted,
        home: PathHome,
    ): PathOutcome {
        if (state.move.serves(state.held, wanted) == Served.Already) return PathOutcome.GoesOn
        when (wanted.need) {
            Need.Required -> renewed(now, Rebind.To(wanted))
            Need.Optional, Need.Prompt, Need.Better, Need.Ahead -> Unit
        }
        return when (want(now, wanted, home)) {
            Want.Moving, Want.Waiting, Want.Unconfirmed, Want.Skipped -> PathOutcome.GoesOn
            Want.NoUsablePath -> PathOutcome.Ends(ConnEnd.NoUsablePath)
        }
    }

    /**
     * The report is a hint, so the socket there is gets probed at once, and one of its own is asked for on the other network. The old one
     * carries until then, and after: nothing closes it on this report.
     */
    private fun wantedAnew(
        now: Nanos,
        wanted: MoveWanted,
        home: PathHome,
    ) {
        // Read before the report is taken: it says the network is there, which is not a datagram from the peer.
        val old = oldPath()
        reported(now, NetworkChange.Rehomed, home)
        if (state.move.reopens(state.held, wanted) == Served.Already) return
        // An optional want is never answered with NoUsablePath: the old path works until its own end says otherwise.
        want(now, wanted.seenAs(old), home)
    }

    /**
     * The socket is wanted where [wanted] says. Before the handshake is confirmed the want is held, and asked once it is (RFC 9000 §9);
     * after, it moves once the path from there can be asked.
     */
    private fun want(
        now: Nanos,
        wanted: MoveWanted,
        home: PathHome,
    ): Want {
        val settled =
            when (wanted.asked) {
                WantCause.Route -> state.move.settledOn(wanted)
                // The same address on another network: the socket there is what it asks to leave.
                WantCause.Reopen -> Served.Not
            }
        val want = hold.want(now, wanted, home.stage.gate(), settled)
        when (want) {
            Want.Moving -> Unit
            Want.Waiting -> home.marks(now, PathMark.Held)
            Want.Unconfirmed -> home.marks(now, PathMark.Unconfirmed)
            Want.NoUsablePath -> home.marks(now, PathMark.Refused)
            Want.Skipped -> home.marks(now, PathMark.Skipped)
        }
        return want
    }

    /**
     * The network a move was asked for is no longer the platform's, so a move held, or asked and not yet migrated to, is given up. One that
     * landed meanwhile is the edge's to judge. Without a socket [PathEvent.RouteHome.home] is where the next one is wanted.
     */
    private fun routeHome(
        now: Nanos,
        event: PathEvent.RouteHome,
        home: PathHome,
    ): PathOutcome =
        when (state.socket) {
            is CarryingSocket.Open ->
                goesOn {
                    when (stays(now, event.ticket, event.home)) {
                        CameBack.GaveUp -> home.marks(now, PathMark.Skipped)
                        CameBack.Nothing -> Unit
                    }
                }
            is CarryingSocket.Gone ->
                when (state.move.serves(state.held, event.home)) {
                    Served.Already -> goesOn { renewed(now, Rebind.To(event.home)) }
                    Served.Not -> wanted(now, event.home, home)
                }
        }

    private fun stays(
        now: Nanos,
        ticket: SocketTicket,
        home: MoveWanted,
    ): CameBack {
        var came = hold.stays(home)
        when (val open = state.move) {
            is Move.Unfinished ->
                if (open.carrying().socket == ticket && open.heading().elsewhere(home) == Elsewhere.Yes) {
                    state.stands(Move.Settled(acts.abandon(open)))
                    came = CameBack.GaveUp
                }
            is Move.Settled, is Move.Landing -> Unit
        }
        rebinds.stays(now, home)
        return came
    }

    /**
     * A move toward the standby link that is still unfinished is given up, its second socket closed, and no rung toward it is owed. A move
     * already landing, or one that carries, is not undone: it carries until a move back. With no socket at all, the rung owed is asked of
     * the default route.
     */
    private fun standbyLetGo(
        now: Nanos,
        home: PathHome,
    ) {
        when (state.socket) {
            is CarryingSocket.Open -> rebinds.unpinned()
            is CarryingSocket.Gone -> rebinds.unpinned(now, state.anywhere())
        }
        hold.unpinned()
        state.several.unpinned()
        when (val open = state.move) {
            is Move.Unfinished ->
                when (open.heading().pin) {
                    is SocketPin.Network -> state.stands(Move.Settled(acts.abandon(open)))
                    is SocketPin.Default -> Unit
                }
            is Move.Settled, is Move.Landing -> Unit
        }
        home.marks(now, PathMark.Unpinned)
    }

    /**
     * A socket is wanted at [now] where [wanted] says ([MoveHold]): an unfinished move is given up first, before the new socket's open is asked, so no
     * promotion of the old one can follow it to the loop. A landing is waited for, except where no socket carries and the landing's path has
     * not answered: that is an attempt like any other, and is given up for the new one.
     */
    private fun open(
        now: Nanos,
        wanted: MoveWanted,
    ): Opening {
        val from =
            when (val move = state.move) {
                is Move.Settled -> move.on
                is Move.Unfinished -> acts.abandon(move)
                is Move.Landing -> {
                    if (move.promotion is Promotion.Asked || state.socket is CarryingSocket.Open) return Opening.AfterLanding
                    when (acts.carry(move.from)) {
                        is PathAnswer.Done -> Unit
                        is PathAnswer.Refused -> return Opening.AfterLanding
                    }
                    acts.resend(move.to)
                    val retry = Retry(now, 0, Pace.begins(now), now)
                    acts.abandon(Move.Stranded(move.from, move.to, Unprobed.ValidationFailed, retry, move.toward))
                }
            }
        val toward =
            when (state.socket) {
                is CarryingSocket.Open -> wanted
                // A path without a socket is dark, so the new one carries at once.
                is CarryingSocket.Gone -> wanted.seenAs(OldPath.Dark(ears.arrivals()))
            }
        when (val spare = state.several.take(toward)) {
            is Spare.None -> Unit
            is Spare.Kept -> return Opening.Asked.also { onto(now, from, spare, toward) }
        }
        val ticket = acts.nextTicket()
        // An ask the loop has not answered by a validation's abandonment bound is given up.
        state.stands(Move.Asked(from, ticket, toward, facts.openAbandonAt(now)))
        acts.open(ticket, toward)
        return Opening.Asked
    }

    /** What the carrying path is known to be at a report: dark when the network was reported down, or the path read silent, and nothing came back since. */
    private fun oldPath(): OldPath =
        when (network.carrying()) {
            Carrying.Dark -> OldPath.Dark(ears.arrivals())
            Carrying.Alive ->
                when (silence.now()) {
                    is PathNews.Silent -> OldPath.Dark(ears.arrivals())
                    is PathNews.Answering, is PathNews.Unheard, is PathNews.Late -> OldPath.Answering
                }
        }

    private fun mark(
        now: Nanos,
        rebound: Rebound,
        home: PathHome,
    ) = when (rebound) {
        Rebound.Asked -> home.marks(now, PathMark.Rebind)
        Rebound.Stale -> home.marks(now, PathMark.RebindStale)
        Rebound.Served -> home.marks(now, PathMark.RebindServed)
        Rebound.Held -> home.marks(now, PathMark.RebindHeld)
        Rebound.Forbidden -> home.marks(now, PathMark.RebindForbidden)
        Rebound.GaveUp -> home.marks(now, PathMark.RebindGaveUp)
        Rebound.Deferred, Rebound.Rested -> Unit
    }
}
