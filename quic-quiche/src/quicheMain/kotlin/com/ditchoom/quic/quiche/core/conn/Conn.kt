@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.LoopTells
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Pushed
import com.ditchoom.io.loop.Shut
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.life.RetiredId
import com.ditchoom.quic.quiche.core.life.ServerProof
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.observe.GateState
import com.ditchoom.quic.quiche.core.observe.OpPlace
import com.ditchoom.quic.quiche.core.observe.OpThread
import com.ditchoom.quic.quiche.core.observe.markThread
import com.ditchoom.quic.quiche.core.observe.threadRole
import com.ditchoom.quic.quiche.core.sched.CallerSend
import com.ditchoom.quic.quiche.core.sched.Entrant
import com.ditchoom.quic.quiche.core.sched.Entry
import com.ditchoom.quic.quiche.core.sched.GateMove
import com.ditchoom.quic.quiche.core.sched.LaneSent
import com.ditchoom.quic.quiche.core.sched.LaneTake
import com.ditchoom.quic.quiche.core.sched.Leave
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.sched.OwnerWord
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.sched.ServeStay
import com.ditchoom.quic.quiche.core.sched.WorkLeft
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.udp.CarryingRoom
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** What a caller that served a connection in place leaves behind. */
private enum class CallerLeaves { WithNothingLeft, WorkToTheLoop }

/**
 * One QUIC connection on one loop: who enters it, and leaving. Whoever holds its [OwnerWord] is inside and the only thread touching its quiche handle: the
 * loop, when a datagram, a deadline or work touches it, or a caller allowed to enter ([CallerPlace.MayEnter]) that finds it free and takes a lane of
 * [socket]; a socket that lends none (see [com.ditchoom.quic.quiche.core.sched.SendRule]) is served by the loop alone. Whoever is inside serves it through
 * [Turn], collects its output and leaves. Any thread hands it work through [submit]. [hold] is the loop's; the flags and [ops] are any thread's.
 */
@LoopOnly
internal class Conn(
    private val turn: Turn,
    private val port: LoopPort<LoopWork, ConnEnd>,
    private val socket: SendPort,
    private val clock: TurnClock,
    private val loopEntrant: Entrant,
    val counts: ConnCounts,
    /** Its loop's list of the connections that keep a read buffer. */
    val rests: RestList,
) {
    /** Any thread: where its observer hears of the loop it is on. */
    val loop: LoopTells get() = port.watch

    /** Any thread: the trail of the operations callers hand this connection. */
    val ops: OpLog = turn.flight().ops
    private val sends = turn.flight().sends

    /** Any thread: what its writes were told is taken. */
    val book: SendBook = turn.book()
    private val owner = OwnerWord()
    private val callerEntrant = Entrant.caller(CALLER_TOKEN)
    private val serveQueued = AtomicInt(IDLE)
    private val timerQueued = AtomicInt(IDLE)

    /** [QUEUED] once the loop, the socket or the server ended the connection: whoever is inside from then on sees it to its end. */
    private val lastServes = AtomicInt(IDLE)
    private val serve = ServeConn(this)
    private val timerWork = TimerWork(this)
    private val onTimer = Runnable { timerFired() }.also(turn::makeTimer)
    private val serverClose = ServerCloseCell()
    private var hold = LoopHold.Out
    private val live = liveTicketOf(this, turn.role(), turn.flight())

    /** Any thread: for how long in all the peer might send no stream data, as [ReceiveRoom.heldBack]. */
    fun heldBack(): Duration = turn.room().heldBack(clock.live())

    /** Any thread: whether the peer may send stream data. */
    fun givesRoom(): Boolean = turn.room().givesRoom()

    /** Any thread: whether the connection has ended, and how. */
    fun life(): Life = turn.life()

    /** Any thread: what is known of who the peer is. */
    fun proof(): ServerProof = turn.proof()

    /** Loop thread: the server closes this connection with NO_ERROR; the thread that collects its CONNECTION_CLOSE marks it out. */
    fun closeForServer() = serverClose.ask().also { submit(ServerCloseWork(serverClose), CallerPlace.HandToLoop) }

    /** Any thread: the connection ended, or the close its server asked for is out of whoever was inside. */
    fun closeSettled(): Boolean = life() is Life.Ended || serverClose.stage() == ServerCloseStage.Out

    /** Any thread. Puts the connection in the loop's next pass: a new client's first flight goes out there. */
    fun start() = scheduleServe()

    /** Any thread. [work] runs inside: on the thread inside, or else here if [place] allows it and on the loop if not. */
    fun submit(
        work: ConnWork,
        place: CallerPlace = CallerPlace.HandToLoop,
    ) {
        placed(work, place)
    }

    /** [submit], saying where [work] went, once it ran when it ran here. */
    fun placed(
        work: ConnWork,
        place: CallerPlace,
    ): OpPlace {
        when (val pushed = turn.push(work)) {
            is Shut<ConnEnd> -> return OpPlace.AfterEnd.also { work.gone(pushed.end) }
            is Pushed.Open -> Unit
        }
        return when (owner.leaveWork()) {
            WorkLeft.ForHolder -> OpPlace.LeftForHolder.also { counts.leftForHolder() }
            WorkLeft.NobodyInside ->
                when (place) {
                    CallerPlace.MayEnter -> enterInPlace()
                    CallerPlace.HandToLoop -> OpPlace.HandedToLoop.also { handToLoop() }
                }
        }
    }

    /** Loop thread: [work] runs inside in this pass's serve, unless a caller is inside, who runs it. */
    fun submitFromLoop(work: ConnWork) = submit(work).also { touch() }

    /** [work], made once for all the times it runs inside in the loop's next pass, after the loop's other connections had their turn. */
    fun nextPassOf(work: ConnWork): NextPassWork = NextPassWork(this, work)

    /** Any thread. */
    fun submitNextPass(work: NextPassWork) = port.submit(work)

    /** Any thread: how many passes the loop has begun. */
    fun pass(): Long = port.passesBegun()

    /** Loop thread: a datagram from [from] on socket [on] at [bytes]' start, read in the pass at [at]; copied for one inside. */
    fun received(
        bytes: NativeBytes,
        length: Int,
        from: PeerKey,
        at: Nanos,
        on: SocketTicket,
    ) {
        when (turn.ingress().reach(touch())) {
            Reach.Direct -> turn.receive(bytes, length, from, clock.held(at), on)
            Reach.Copy -> copyForHolder(bytes, length, from, on)
        }
    }

    /** Any thread: the connection's datagrams, for the queue a caller offers sends to and the room one may carry. */
    fun datagrams(): Datagrams = turn.datagrams()

    fun lingerView(): LingerView = turn.lingerView(clock.live())

    /** Any thread: how many new connection ids the loop should route to this connection, taken once. */
    fun idsWanted(): Int = turn.idsWanted()

    /** Any thread: the ids this connection's peer retired since the last call, taken once. */
    fun idsRetired(): List<RetiredId> = turn.idsRetired()

    /**
     * Loop thread, once or more per pass: serves the connection at one clock reading if the loop is inside; it leaves at [sent]. While datagrams wait for
     * [room] on the carrying socket only what leaves from others is collected, into [beside], and the loop stays inside.
     */
    fun turn(
        out: SendBatch,
        beside: SendBatch = out,
        room: CarryingRoom = CarryingRoom.Open,
    ): Collected {
        if (hold == LoopHold.Out) return Collected.Everything
        when (val collected = turn.serve(clock.begins(), out, beside, room, onTimer).also { serverClose.collected(turn.life()) }) {
            // The loop is inside until what is left is collected, whatever its last serve left ([sent]).
            Collected.MoreWaiting, Collected.HeldBack, Collected.Overtaken -> return collected.also { hold = LoopHold.In }
            Collected.CloseOut -> hold = LoopHold.SendingClose
            Collected.Everything, Collected.Abandoned -> hold = LoopHold.Sending
        }
        // Its close is in the pass's batch: the server sees it out in this pass, with no wake.
        serverClose.out()
        return Collected.Everything
    }

    /** Loop thread, inside: the reading its last [turn] began at. */
    fun turnedAt(): Nanos = clock.heldAt()

    /**
     * Loop thread, after [turn]'s batch of [held] datagrams was handed to the socket, which left [refused] of them: a move of its room is recorded, and
     * a silent connection whose full socket takes datagrams again hears of it, in a serve of this pass.
     */
    fun handedOver(
        held: Int,
        refused: Int,
    ) {
        if (hold == LoopHold.Out) return
        val room = socket.room()
        val moved =
            turn.flight().room(
                clock.heldAt(),
                room,
                when (room) {
                    GateState.Full -> refused
                    GateState.Open -> held
                },
            )
        if (moved == GateMove.Moved && room == GateState.Open && turn.silent()) submit(roomAgainWork())
    }

    /** Loop thread, with [turn]'s batch sent or dropped: the loop leaves, so no caller sent ahead of it; [Collected.MoreWaiting] to stay, a close out to end. */
    fun sent(): Collected {
        if (hold == LoopHold.SendingClose) return Collected.MoreWaiting.also { hold = LoopHold.In }
        if (hold != LoopHold.Sending) return Collected.Everything
        hold = LoopHold.In
        if (owner.tryLeave(loopEntrant) == Leave.WorkArrived) return Collected.MoreWaiting
        hold = LoopHold.Out
        freeWhenNobodyInside()
        return Collected.Everything
    }

    /**
     * Loop thread, or a thread the stopped loop answered: the loop stopped or failed, or the socket died, and the
     * connection ends with [end] inside: here when it is free or the loop holds it, else on the caller inside.
     */
    fun endWithLoop(end: ConnEnd) {
        // Said before it is pushed: a caller that leaves at its bound looks again once it is out ([leftWithWork]).
        lastServes.store(QUEUED)
        if (turn.push(EndWork(end)) is Shut<ConnEnd>) return
        when (owner.leaveWork()) {
            WorkLeft.ForHolder -> if (hold != LoopHold.Out) finishAsLoop()
            WorkLeft.NobodyInside ->
                when (owner.tryEnter(loopEntrant)) {
                    Entry.Entered -> {
                        hold = LoopHold.In
                        counts.facts.loopEntered()
                        finishAsLoop()
                    }
                    Entry.Busy -> Unit
                }
        }
        // An end that leaves a close to send or a linger to keep is served once more, so the loop writes or drops the close, arms
        // the linger and the endpoint can leave; with the loop out of passes, nothing else would ever serve the ended connection.
        if (turn.life() is Life.Lingering) scheduleServe()
    }

    /** Inside, as the loop, with nothing left to send: runs what is queued and leaves, or frees a connection let go of and never leaves. */
    private fun finishAsLoop() {
        if (turn.releaseAsked() == ReleaseAsk.Yes) {
            hold = LoopHold.Out
            return free()
        }
        do {
            turn.drain()
        } while (owner.tryLeave(loopEntrant) == Leave.WorkArrived)
        hold = LoopHold.Out
        freeWhenNobodyInside()
    }

    /** Loop thread, past the last pass: frees quiche's memory once nobody is inside, then runs [then]; a loop inside leaves first. */
    fun release(then: Runnable) {
        turn.requestRelease(then)
        if (hold != LoopHold.Out) finishAsLoop() else freeWhenNobodyInside()
    }

    /** Any thread: a reading of the loop's clock now. */
    internal fun liveNanos(): Long = clock.live().value

    /** Inside: the loop's clock reading, which the connection's deadlines are armed on. */
    internal fun nowInside(): Long = clock.now().value

    internal fun touchedByLoop() = serveQueued.store(IDLE).also { touch() }

    internal fun timerFiredInside() = timerQueued.store(IDLE).also { turn.expire(clock.now()) }

    /** Loop thread: an ended connection's deadline fell due: whoever is inside serves its linger again, else the loop. */
    internal fun timerFiredAfterEnd() = timerQueued.store(IDLE).also { if (owner.leaveWork() == WorkLeft.NobodyInside) scheduleServe() }

    /** The loop enters, if nobody is inside. One let go of has no pass ahead to leave in: entered before its last caller frees it, it is freed here. */
    private fun touch(): LoopHold {
        if (hold != LoopHold.Out) return hold
        hold =
            when (owner.tryEnter(loopEntrant)) {
                Entry.Entered -> LoopHold.In.also { counts.facts.loopEntered() }
                Entry.Busy -> LoopHold.Out
            }
        if (hold == LoopHold.In && turn.releaseAsked() == ReleaseAsk.Yes) finishAsLoop()
        return hold
    }

    private fun copyForHolder(
        bytes: NativeBytes,
        length: Int,
        from: PeerKey,
        on: SocketTicket,
    ) {
        val work =
            when (val copy = turn.ingress().copy(bytes, length, from, on)) {
                is CopiedWork -> copy
                is Copy.Dropped -> return
            }
        when (val pushed = turn.push(work)) {
            is Shut<ConnEnd> -> {
                turn.ingress().copyRefused()
                return work.gone(pushed.end)
            }
            is Pushed.Open -> Unit
        }
        when (owner.leaveWork()) {
            WorkLeft.ForHolder -> Unit
            WorkLeft.NobodyInside -> scheduleServe()
        }
    }

    /** A caller, with the connection free, takes a lane and the connection, serves it, sends in place and leaves. */
    private fun enterInPlace(): OpPlace {
        val lane =
            when (val taken = socket.takeLane()) {
                is CallerSend -> taken
                is LaneTake.None -> return OpPlace.HandedToLoop.also { handToLoop() }
            }
        when (owner.tryEnter(callerEntrant)) {
            Entry.Busy -> socket.returnLane(lane)
            Entry.Entered -> return OpPlace.InPlace.also {
                counts.facts.callerEntered()
                serveAsCaller(lane)
            }
        }
        counts.leftForHolder()
        return OpPlace.LeftForHolder
    }

    private fun serveAsCaller(first: CallerSend) {
        counts.enteredInPlace()
        val role = threadRole().also { markThread(OpThread.Lane) }
        var lane: LaneTake = first
        var leaving = CallerLeaves.WithNothingLeft
        val began = clock.live()
        var now = began
        var served = 0
        while (true) {
            clock.pinHere(now)
            val collected =
                when (val held = lane) {
                    is CallerSend -> {
                        val wrote = turn.serveAsCaller(now, held.batch, socket.behindLanes(), onTimer)
                        serverClose.collected(turn.life())
                        if (held.batch.pending > 0) {
                            if (socket.sendInPlace(held, sends, now) == LaneSent.Deferred) lane = LaneTake.None
                            turn.flight().roomRecorded(socket.room())
                        }
                        wrote
                    }
                    is LaneTake.None -> turn.drainAsCaller(now)
                }
            // A close sent in place is out and the next serve ends the connection; one handed to the loop goes first in its serve.
            val more = collected == Collected.MoreWaiting || collected == Collected.CloseOut
            if (!more && owner.tryLeave(callerEntrant) == Leave.Left) {
                // quiche holds output for a socket whose lanes wait: the loop has those, and serves the connection once they are out.
                if (collected == Collected.HeldBack || collected == Collected.Overtaken) leaving = CallerLeaves.WorkToTheLoop
                break
            }
            now = clock.live()
            served++
            // A close sent, or an end, is one more serve from done, and nothing new comes after it.
            if (collected == Collected.CloseOut || turn.life() !is Life.Open) continue
            if (ServeStay.after(served, began, now) == ServeStay.Leaves && leftWithWork()) {
                leaving = CallerLeaves.WorkToTheLoop
                break
            }
        }
        clock.unpinHere()
        markThread(role)
        try {
            freeWhenNobodyInside()
        } finally {
            left(lane, leaving)
        }
    }

    /** The caller is out: its lane goes back, and the loop is told what is left to it. */
    private fun left(
        lane: LaneTake,
        how: CallerLeaves,
    ) {
        var leaving = how
        when (val last = lane) {
            is CallerSend -> {
                // A failure can leave datagrams collected for a connection that has ended: they are not sent.
                last.batch.took(last.batch.pending)
                socket.returnLane(last)
                // A connection this caller ended is let go of by its endpoint, which leaves only in a pass of the loop; no datagram or
                // timer is left to start one (the end disarmed the timer), so the loop is told.
                when (turn.life()) {
                    is Life.Ended, is Life.Lingering -> {
                        counts.endLeftToLoop()
                        scheduleServe()
                    }
                    is Life.Open -> Unit
                }
                // Every pass of this entry served and sent in place, so a close that ran in it is out.
                if (serverClose.out() == Moved.Yes) port.poke()
            }
            // The last passes only ran work: the loop collects and sends what they left, a close among it.
            is LaneTake.None -> leaving = CallerLeaves.WorkToTheLoop
        }
        // Asked for once nobody is inside, so the loop's serve, or the caller that entered meanwhile, finds what was left.
        when (leaving) {
            CallerLeaves.WorkToTheLoop -> {
                counts.workLeftToLoop()
                handToLoop()
            }
            CallerLeaves.WithNothingLeft -> Unit
        }
    }

    /**
     * The caller inside, at its bound: whether it left, with work still queued. A connection that is being ended may have no pass of the
     * loop ahead, so it is the caller's until it is over. The ending is looked at again once the caller is out: one asked for before
     * found it inside and left the end to it, and one asked for after finds nobody and enters.
     */
    private fun leftWithWork(): Boolean {
        if (isEnding()) return false
        owner.leaveWithWork()
        return !(isEnding() && owner.tryEnter(callerEntrant) == Entry.Entered)
    }

    private fun isEnding(): Boolean = lastServes.load() == QUEUED || turn.releaseAsked() == ReleaseAsk.Yes

    /**
     * Any thread the stopped loop answered: the serve it was asked for will not come. What a caller left to it, the connection's end
     * among it, runs here; with one inside, that one runs it.
     */
    internal fun loopGone() {
        serveQueued.store(IDLE)
        if (owner.tryEnter(callerEntrant) == Entry.Busy) return
        val now = clock.live().also(clock::pinHere)
        do turn.drainAsCaller(now) while (owner.tryLeave(callerEntrant) == Leave.WorkArrived)
        clock.unpinHere()
        freeWhenNobodyInside()
    }

    private fun handToLoop() {
        counts.handedToLoop()
        scheduleServe()
    }

    /** Whoever leaves calls this: with a release asked for and nobody inside, it enters for good and frees. */
    private fun freeWhenNobodyInside() {
        if (turn.releaseAsked() == ReleaseAsk.No) return
        when (owner.tryEnter(loopEntrant)) {
            Entry.Busy -> Unit
            Entry.Entered -> free()
        }
    }

    /** Inside for good. */
    private fun free() =
        try {
            turn.free(clock.live())
        } finally {
            live.freed()
        }

    private fun scheduleServe() =
        run {
            if (serveQueued.compareAndSet(IDLE, QUEUED)) {
                counts.serveQueued()
                port.submit(serve)
            }
        }

    /** Loop thread: the connection's deadline fell due; quiche's timeout runs inside, with the other work. */
    private fun timerFired() = run { if (timerQueued.compareAndSet(IDLE, QUEUED)) submit(timerWork) }
}
