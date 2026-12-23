@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Pushed
import com.ditchoom.io.loop.Shut
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.life.RetiredId
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.observe.OpPlace
import com.ditchoom.quic.quiche.core.observe.OpThread
import com.ditchoom.quic.quiche.core.observe.markThread
import com.ditchoom.quic.quiche.core.observe.threadRole
import com.ditchoom.quic.quiche.core.sched.CallerSend
import com.ditchoom.quic.quiche.core.sched.Entrant
import com.ditchoom.quic.quiche.core.sched.Entry
import com.ditchoom.quic.quiche.core.sched.LaneSent
import com.ditchoom.quic.quiche.core.sched.LaneTake
import com.ditchoom.quic.quiche.core.sched.Leave
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.sched.OwnerWord
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.sched.WorkLeft
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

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
    /** Any thread: the trail of the operations callers hand this connection. */
    val ops: OpLog = turn.flight().ops
    private val sends = turn.flight().sends

    /** Any thread: what its writes were told is taken. */
    val book: SendBook = turn.book()
    private val owner = OwnerWord()
    private val callerEntrant = Entrant.caller(CALLER_TOKEN)
    private val serveQueued = AtomicInt(IDLE)
    private val timerQueued = AtomicInt(IDLE)
    private val serve = ServeConn(this)
    private val timerWork = TimerWork(this)
    private val onTimer = Runnable { timerFired() }.also(turn::makeTimer)
    private val serverClose = ServerCloseCell()
    private var hold = LoopHold.Out
    private val live = liveTicketOf(this, turn.role(), turn.flight())

    /** Any thread: whether the connection has ended, and how. */
    fun life(): Life = turn.life()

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
        from: PathKey,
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

    /** Loop thread, once or more per pass: serves the connection at one clock reading if the loop is inside; it leaves at [sent]. */
    fun turn(out: SendBatch): Collected {
        if (hold == LoopHold.Out) return Collected.Everything
        when (turn.serve(clock.begins(), out, onTimer).also { serverClose.collected(turn.life()) }) {
            Collected.MoreWaiting -> return Collected.MoreWaiting
            Collected.CloseOut -> hold = LoopHold.SendingClose
            Collected.Everything, Collected.Abandoned -> hold = LoopHold.Sending
        }
        // Its close is in the pass's batch: the server sees it out in this pass, with no wake.
        serverClose.out()
        return Collected.Everything
    }

    /** Loop thread, inside: the reading its last [turn] began at. */
    fun turnedAt(): Nanos = clock.heldAt()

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

    /** Inside, as the loop, with nothing left to send: runs what is queued and leaves. */
    private fun finishAsLoop() {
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

    private fun touch(): LoopHold {
        if (hold != LoopHold.Out) return hold
        hold =
            when (owner.tryEnter(loopEntrant)) {
                Entry.Entered -> LoopHold.In.also { counts.facts.loopEntered() }
                Entry.Busy -> LoopHold.Out
            }
        return hold
    }

    private fun copyForHolder(
        bytes: NativeBytes,
        length: Int,
        from: PathKey,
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
        while (true) {
            val now = clock.live().also(clock::pinHere)
            val collected =
                when (val held = lane) {
                    is CallerSend -> {
                        val served = turn.serveAsCaller(now, held.batch, onTimer)
                        serverClose.collected(turn.life())
                        if (held.batch.pending > 0 && socket.sendInPlace(held, sends, now) == LaneSent.Deferred) lane = LaneTake.None
                        served
                    }
                    is LaneTake.None -> turn.drainAsCaller(now)
                }
            // A close sent in place is out and the next serve ends the connection; one handed to the loop goes first in its serve.
            if (collected == Collected.MoreWaiting || collected == Collected.CloseOut) continue
            if (owner.tryLeave(callerEntrant) == Leave.Left) break
        }
        clock.unpinHere()
        markThread(role)
        freeWhenNobodyInside()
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
            is LaneTake.None -> handToLoop()
        }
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
            Entry.Entered -> turn.free(clock.live()).also { live.freed() }
        }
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
