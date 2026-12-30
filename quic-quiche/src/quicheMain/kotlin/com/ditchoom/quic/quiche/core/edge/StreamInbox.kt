@file:OptIn(ExperimentalAtomicApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.asTheAppThrewIt
import com.ditchoom.io.decode.threadAllocatedBytes
import com.ditchoom.io.decode.threadAllocationMeasured
import com.ditchoom.io.loop.Queue
import com.ditchoom.io.loop.reportOnThisThread
import com.ditchoom.outcome.End
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.ReceiverPlace
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.HandedOnceWork
import com.ditchoom.quic.quiche.core.conn.HeldOver
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.deliveredOnLane
import com.ditchoom.quic.quiche.core.observe.discardedOnLane
import com.ditchoom.quic.quiche.core.sched.HandlerSite
import com.ditchoom.quic.quiche.core.stream.Awaits
import com.ditchoom.quic.quiche.core.stream.HeldFor
import com.ditchoom.quic.quiche.core.stream.Retry
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.Waiter
import com.ditchoom.trace.BlockedLoop
import com.ditchoom.trace.CallbackAllocated
import com.ditchoom.trace.Evidence
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.LoopCallbackWatch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Hands a stream's bytes to its [receiver] on the connection's handler [lane]: the loop reads everything quiche holds
 * for the stream into one buffer, had only while there are bytes ([LentBytes]), hands it to the lane, and reads nothing more until the receiver returned. So a receiver slow to return keeps the stream's
 * flow-control window shut, and the bytes held for it are bounded by the window and this buffer. The lane gives the
 * stream back to the loop after each call.
 *
 * A receiver takes what it can, as the buffer's position says; the rest stays in the buffer and is offered again,
 * first in the next call: at once when the receiver took some, else with the next bytes or the end that arrive or once the
 * stream's own send queue makes room (a reply the queue could not take). Until the held bytes are taken, the buffer's
 * room is what the loop reads into, so a receiver that takes nothing holds the peer back.
 *
 * A stream read before starts with the buffer those reads kept their bytes in, and with the end they met.
 *
 * The connection's end does not cut the stream short: what was received by then comes behind the bytes the receiver left, call by call,
 * and then the stream's own end, or the connection's where the stream had none. Nobody is inside the connection any more, so whoever has the call
 * ([out]) goes on ([goesOn]), and what the receiver leaves is shown it with more behind it, until it is shown all there is.
 *
 * The loop owns the buffer while no delivery is out, the lane while one is; the hand-offs between them order the two.
 */
@Queue
internal class StreamInbox(
    private val connection: InboxHost,
    private val stream: QuicStreamId,
    private val lane: CoroutineDispatcher,
    private val receiver: QuicStreamReceiver,
    private val failedCode: com.ditchoom.quic.QuicAppErrorCode,
    /** Where the receiver's replies go: with room there, a receiver that takes nothing waits for bytes alone. */
    private val replies: RoomSource,
    before: InboxBefore = InboxBefore.Nothing,
) : ConnWork(),
    Reading.Given,
    Waiter,
    RoomListener {
    /** Written by the loop before a delivery goes to the lane, and by the lane in it; the hand-offs order the two. */
    private var lent = connection.lentBytes()
    private val out = AtomicInt(IDLE)

    private val pace = AtomicReference(InboxPace.Moving)

    private var ending: InboxEnding = InboxEnding.Not

    /** Whether the app still wants the stream, until its [stopped]: written inside, and after the connection's end by whoever stops it. */
    @Volatile
    private var wants = InboxWants.Stream

    /** The reads whose kept bytes this has yet to take: written inside, and after the connection's end by the one thread that takes them. */
    @Volatile
    private var before = before
    private val deliver = Runnable { deliverOnLane() }

    /** The read-again work, queued at most once: the lane hands it after each call and the loop when send room is made. */
    private val again = Again()

    override fun run(inside: Inside) = guarded({ failed(inside.streams) }) { began(inside) }

    private fun began(inside: Inside) {
        when (wants) {
            InboxWants.Nothing -> return
            InboxWants.Stream -> Unit
        }
        when (takeOver(inside.streams)) {
            TookOver.Yes -> Unit
            TookOver.Later -> return
        }
        when (ending) {
            // The reads before met the stream's end: what they kept and the end are delivered, and quiche has no more.
            is InboxEnding.With -> {
                drain(inside.streams)
                return
            }
            is InboxEnding.Not -> Unit
        }
        seats(inside.streams, drain(inside.streams))
    }

    /** Inside: the stream's reader from here, or not, as a look [answered]. */
    private fun seats(
        table: StreamTable,
        answered: Retry,
    ) = when (answered) {
        Retry.Again -> table.park(stream, this, Awaits.Reply) { streamGone() }
        Retry.Held -> table.park(stream, this, Awaits.Nothing) { streamGone() }
        Retry.Settled -> table.unpark(stream, this)
    }

    /**
     * Inside: the stream is spent, so no arrival and no end of the connection comes to this any more. The receiver is told now, and what it
     * left is dropped; with a call out, that call hands [again], which finds the stream so once more.
     */
    private fun streamGone() {
        if (!out.compareAndSet(IDLE, OUT)) return
        when (ending) {
            is InboxEnding.Not -> ending = InboxEnding.With(publicEndOf(ConnEnd.Released).asEnd())
            is InboxEnding.With -> Unit
        }
        tellEnd()
    }

    override fun retry(table: StreamTable): Retry =
        userCode({
            failed(table)
            Retry.Settled
        }) { drain(table) }

    /**
     * Inside: memory of the connection's factory threw in the inbox's hands. The stream is given up as one whose receiver threw is, and
     * the receiver told so if no call is out; one that is out hears it when it returns. The connection's other streams go on.
     */
    private fun failed(table: StreamTable) {
        dropBefore()
        ending = InboxEnding.With(End.WeReset(failedCode))
        table.stopReading(stream, failedCode, AbortWhy.ReceiverThrew)
        table.unpark(stream, this)
        if (out.compareAndSet(IDLE, OUT)) tellEnd()
    }

    /** Any thread: the app stopped reading the stream. The receiver is called no more, a call that is out aside, and hears no end. */
    fun stopped() = connection.handToLoop(Stopped())

    /** Inside, with nothing wanted: the memory and the seat go back now, or as the call that is out returns. */
    private fun leave() {
        if (out.compareAndSet(IDLE, OUT)) letGo()
    }

    /** What the reads before kept is not delivered: their buffer goes back. */
    private fun dropBefore() {
        when (val now = before) {
            is InboxBefore.Reads -> now.inbox.dropPassed()
            is InboxBefore.Nothing -> Unit
        }
        before = InboxBefore.Nothing
    }

    /** With the call taken: the receiver is told [ending] and nothing before it. */
    private fun tellEnd() {
        lent.giveBack()
        lane.dispatch(HandlerSite.Unnamed, deliver)
    }

    /** Takes what the reads before kept, and the end they met: the first call's bytes, and the end after them. */
    private fun takeOver(table: StreamTable): TookOver {
        val reads =
            when (val now = before) {
                is InboxBefore.Reads -> now.inbox
                is InboxBefore.Nothing -> return TookOver.Yes
            }
        return takeOver(reads) { connection.handToLoop(this) }.also {
            when (it) {
                TookOver.Yes -> {
                    reads.passedOn()
                    table.unpark(stream, reads)
                }
                TookOver.Later -> Unit
            }
        }
    }

    /** What [reads] kept, and the end they met, are this one's from here, or once [ready] runs. */
    private fun takeOver(
        reads: ReadInbox,
        ready: Runnable,
    ): TookOver {
        when (reads.passedTo(ready)) {
            PassedOn.Taken -> lent = reads.kept()
            PassedOn.LetGo -> Unit
            PassedOn.Later -> return TookOver.Later
        }
        before = InboxBefore.Nothing
        when (val met = reads.endMet()) {
            is ReadEnd.Open -> Unit
            is ReadEnd.Ended ->
                ending =
                    when (val answer = met.answer) {
                        is ReadNext.Ended -> InboxEnding.With(answer.end.asEnd())
                        is ReadNext.Lent, is ReadNext.Held, is ReadNext.Unmet, is ReadNext.DeadlinePassed, is ReadNext.Closed,
                        is ReadNext.Busy, is ReadNext.Refused, is ReadNext.Cancelled,
                        -> InboxEnding.With(publicEndOf(ConnEnd.Released).asEnd())
                    }
        }
        return TookOver.Yes
    }

    /**
     * Reads what quiche holds after the held bytes and hands both to the lane, unless a delivery is still out. Bytes are wanted
     * ([Retry.Again]) while no call is out and the buffer has room for them; the call's return looks again ([Again]).
     */
    private fun drain(table: StreamTable): Retry {
        when (wants) {
            InboxWants.Nothing -> {
                leave()
                return Retry.Settled
            }
            InboxWants.Stream -> Unit
        }
        if (out.load() == OUT) return whileOut()
        val held = lent.kept()
        val endWasMet = ending is InboxEnding.With
        if (lent.until > lent.room - lent.room / 4) lent.compact()
        when (ending) {
            is InboxEnding.Not ->
                table.fill(stream, lent, { why -> ending = InboxEnding.With(why.asEnd()) }) {
                    // quiche refused the read of an open stream: nothing more comes on it.
                    ending = InboxEnding.With(publicEndOf(ConnEnd.Released).asEnd())
                }
            is InboxEnding.With -> Unit
        }
        val length = lent.kept()
        val ended = ending !is InboxEnding.Not
        val moving = pace.load() == InboxPace.Moving
        // The end is news too: bytes the receiver waited for more of are offered once more with it.
        if (length > held || (ended && (held == 0 || !endWasMet)) || (moving && (held > 0 || ended))) {
            // Asked before the call is out: what this throws finds the buffer still the loop's.
            val onLoop = length > 0 && runsOnLoop()
            out.store(OUT)
            if (onLoop) deliverOnLoop() else lane.dispatch(HandlerSite.Unnamed, deliver)
            return if (ended) Retry.Settled else Retry.Held
        }
        return when {
            // The receiver holds bytes it takes once it has room to reply: until then, the connection's end is the inbox's to hear.
            ended -> if (length > 0) Retry.Held else Retry.Settled
            length == lent.room -> Retry.Held
            else -> Retry.Again
        }
    }

    /** What a look that finds a call out answers. With the end known that call may be the last: one that goes on hands [again], which looks then. */
    private fun whileOut(): Retry =
        when (ending) {
            is InboxEnding.Not -> Retry.Held
            is InboxEnding.With -> Retry.Settled
        }

    /** Whether the receiver asks, with the bytes in view, to be called here on the loop in this pass. */
    private fun runsOnLoop(): Boolean {
        lent.shows(lent.from, lent.until)
        return userCode(failed = { false }) { receiver.placeFor(lent.answer.bytes) == ReceiverPlace.Loop }
    }

    /**
     * The receiver's call, made in the pass that read the bytes, timed against the loop's turn: a call that held the loop
     * longer is kept as the flight evidence of a blocked loop. What the receiver throws gives the stream up, as on the lane,
     * and is reported on this thread's uncaught handler.
     */
    private fun deliverOnLoop() {
        val clock = connection.clocks.monotonic
        val measure = threadAllocationMeasured && connection.counts.callbackCalled() % LoopCallbackWatch.sampleEvery() == 0L
        val began = clock.now().raw
        val allocatedBefore = if (measure) threadAllocatedBytes() else 0L
        userCode(failed = { thrown -> reportOnThisThread(thrown.asTheAppThrewIt()) }) { deliverOnLane() }
        val allocated = if (measure) threadAllocatedBytes() - allocatedBefore else 0L
        val took = clock.now().raw - began
        if (measure) allocationOf(allocated)
        if (took > connection.decodePolicy.turnBudgetNanos) {
            val session = connection.overranOnLoop()
            when (FlightEvidence.current()) {
                is Evidence.Off -> Unit
                is Evidence.Keeping ->
                    FlightEvidence.add(
                        BlockedLoop("the loop of the connection", session, "the receiver of stream ${stream.id}", took.nanoseconds),
                    )
            }
        }
    }

    /** A measured call allocated [bytes]: counted, and kept as the flight evidence of a callback over its budget. */
    private fun allocationOf(bytes: Long) {
        connection.counts.callbackMeasured(bytes)
        val budget = LoopCallbackWatch.budgetBytes()
        if (bytes <= budget) return
        connection.counts.callbackAllocationOverran()
        when (FlightEvidence.current()) {
            is Evidence.Off -> Unit
            is Evidence.Keeping ->
                FlightEvidence.add(
                    CallbackAllocated(
                        "the loop of the connection",
                        connection.overranSession(),
                        "the receiver of stream ${stream.id}",
                        bytes,
                        budget,
                    ),
                )
        }
    }

    override val heldFor: HeldFor get() = HeldFor.Receiver

    /**
     * Any thread, again and again until the receiver heard the stream's end: the end comes to the parked reader and to the work it queued, and that work
     * is handed after each call and refused. The first to take the call goes on.
     */
    override fun connectionEnded(end: ConnEnd) {
        when (val now = before) {
            is InboxBefore.Reads ->
                when (takeOver(now.inbox) { connectionEnded(end) }) {
                    TookOver.Yes -> Unit
                    TookOver.Later -> return
                }
            is InboxBefore.Nothing -> Unit
        }
        while (out.compareAndSet(IDLE, OUT)) {
            when (wants) {
                InboxWants.Stream -> Unit
                InboxWants.Nothing -> return letGo()
            }
            var next = AfterEnd.Failed
            userCode({ next = AfterEnd.Failed }) { next = goesOn(end) }
            when (next) {
                AfterEnd.Call -> return lane.dispatch(HandlerSite.Unnamed, deliver)
                AfterEnd.Failed -> {
                    ending = InboxEnding.With(End.WeReset(failedCode))
                    return tellEnd()
                }
                AfterEnd.WaitsForRoom -> {
                    out.store(IDLE)
                    // Room made while this had the call found nobody to hand it to.
                    if (pace.load() == InboxPace.Stalled) return
                }
            }
        }
    }

    /**
     * With the call taken, after the connection's end: all that was received lies behind what the receiver left, and the next of it is in hand for a call.
     * A receiver that took none of it is shown more the next time, so it comes to see all there is; one that saw all and took none waits for its replies'
     * room if they have none, which the end of the stream's send queue makes at the latest.
     */
    private fun goesOn(end: ConnEnd): AfterEnd {
        val stalled = pace.load() == InboxPace.Stalled
        val sawAll = lent.shown() == Shown.All
        val before = lent.kept()
        lent.rest { kept -> connection.behind(stream, kept) }
        val news = lent.kept() > before || ending is InboxEnding.Not
        if (ending is InboxEnding.Not) ending = InboxEnding.With(endAfter(end))
        if (lent.kept() == 0) return AfterEnd.Call
        if (stalled && sawAll && !news) return AfterEnd.WaitsForRoom
        lent.inHand(1)
        return AfterEnd.Call
    }

    /** The stream's own end when it had one, else the connection's. */
    private fun endAfter(end: ConnEnd): End =
        when (val over = connection.over(stream)) {
            is HeldOver.Finished -> End.PeerFinished
            is HeldOver.Reset -> End.PeerReset(over.code)
            is HeldOver.Closed -> publicEndOf(end).asEnd()
        }

    override fun gone(end: ConnEnd) = connectionEnded(end)

    // ---- the lane ----

    /** One call: a receiver that throws gives the stream up, so the peer is told to stop, and nothing more is called. */
    private fun deliverOnLane() {
        var call = InboxCall.Threw
        try {
            call = called()
        } finally {
            when (call) {
                InboxCall.GoesOn -> Unit
                InboxCall.Ended -> letGo()
                InboxCall.Threw -> {
                    connection.stopReading(stream, failedCode, AbortWhy.ReceiverThrew)
                    // Behind the stop: with nobody reading, the stopped stream's entry can go.
                    connection.handToLoop(Leaves())
                    letGo()
                }
            }
        }
    }

    /**
     * Hands the receiver what the loop read after what it held, keeps what the receiver left, then the end once nothing
     * is held, else gives the stream back to the loop.
     */
    private fun called(): InboxCall {
        val length = lent.kept()
        // Asked before the call: a receiver that found room for a reply and took nothing waits for bytes.
        val room = if (ending is InboxEnding.With) replies.hasRoom() else RoomNow.No
        if (length > 0) {
            lent.shows(lent.from, lent.until)
            pace.store(InboxPace.InCall)
            receiver.onBytes(lent.answer.bytes)
            lent.left(Unread.Kept)
            // With all of them taken the memory goes back here, before the loop looks for more.
            lent.fit(0, LentBytes.ROOM)
            val held = lent.kept()
            val taken = length - held
            connection.counts.facts.deliveredOnLane(stream.id, taken, false)
            // Room made during a call that took nothing turned InCall into RoomInCall: the held bytes move.
            if (taken > 0 || held == 0 || !pace.compareAndSet(InboxPace.InCall, InboxPace.Stalled)) pace.store(InboxPace.Moving)
        }
        when (val now = ending) {
            is InboxEnding.With ->
                if (lent.kept() == 0 || nothingMoreFor(room)) {
                    // Stopped while this call was on its way: it hears no end.
                    if (wants == InboxWants.Nothing) return InboxCall.Ended
                    if (now.end == End.PeerFinished) connection.counts.facts.deliveredOnLane(stream.id, 0, true)
                    receiver.onEnd(now.end)
                    return InboxCall.Ended
                }
            is InboxEnding.Not -> Unit
        }
        out.store(IDLE)
        // Held bytes that move are offered again there; a receiver that took none waits for new bytes, or for send room ([roomMade]).
        again.hand(connection::handToLoop)
        return InboxCall.GoesOn
    }

    /**
     * Whether the stream is over with bytes nobody will take: the receiver took none in the call, no more come, and it had [room] for a
     * reply and has it still, so that is not what it waits for. A frame the peer cut short ends like this. They are dropped, and told so.
     */
    private fun nothingMoreFor(room: RoomNow): Boolean {
        if (lent.shown() == Shown.Part) return false
        if (room == RoomNow.No || pace.load() != InboxPace.Stalled || replies.hasRoom() == RoomNow.No) return false
        connection.counts.facts.discardedOnLane(stream.id, lent.kept())
        lent.left(Unread.Dropped)
        return true
    }

    /**
     * The stream's send queue made room: held bytes a stalled receiver could not reply to are offered again, and room
     * made while a call is out is kept, so a call that then takes nothing does not wait for room already made.
     */
    fun roomMade() {
        while (true) {
            when (val now = pace.load()) {
                InboxPace.Stalled -> if (pace.compareAndSet(now, InboxPace.Moving)) return again.hand(connection::handToLoop)
                InboxPace.InCall -> if (pace.compareAndSet(now, InboxPace.RoomInCall)) return
                InboxPace.Moving, InboxPace.RoomInCall -> return
            }
        }
    }

    private fun letGo() {
        lent.giveBack()
        connection.receiverLeft(stream)
    }

    /** Back inside after a delivery: reads what quiche held meanwhile, since no new datagram may come to wake the reader. */
    internal inner class Again : HandedOnceWork() {
        override fun runs(inside: Inside) = on(inside.streams)

        fun on(table: StreamTable) = seats(table, retry(table))

        /** With a call out the receiver is told once that call hands this again. */
        override fun refused(end: ConnEnd) = connectionEnded(end)
    }

    /** No call follows one that threw: this reads the stream no more. */
    internal inner class Leaves : ConnWork() {
        override fun run(inside: Inside) = on(inside.streams)

        fun on(table: StreamTable) {
            // The call that threw stays out: a look that comes behind this finds the stream over.
            ending = InboxEnding.With(End.WeReset(failedCode))
            table.unpark(stream, this@StreamInbox)
        }

        /** The connection's streams end with it. */
        override fun gone(end: ConnEnd) = Unit
    }

    /** The app's stop, behind the stop of the stream itself. */
    internal inner class Stopped : ConnWork() {
        override fun run(inside: Inside) = on(inside.streams)

        fun on(table: StreamTable) {
            wants = InboxWants.Nothing
            when (val now = before) {
                is InboxBefore.Reads -> table.unpark(stream, now.inbox)
                is InboxBefore.Nothing -> Unit
            }
            dropBefore()
            table.unpark(stream, this@StreamInbox)
            leave()
        }

        /** The connection ended, and with nothing more wanted no call follows the one that may be out. */
        override fun gone(end: ConnEnd) {
            wants = InboxWants.Nothing
            when (before) {
                // Whoever takes what the reads kept looks at what is wanted after it.
                is InboxBefore.Reads -> Unit
                is InboxBefore.Nothing -> connectionEnded(end)
            }
        }
    }

    /** What follows once the connection ended and the receiver's call is taken. */
    private enum class AfterEnd {
        /** The receiver is called, with bytes or with the stream's end. */
        Call,

        /** It saw every byte and took none, and its replies have no room yet. */
        WaitsForRoom,

        /** The connection's memory threw: the stream is given up. */
        Failed,
    }

    private companion object {
        const val IDLE = 0
        const val OUT = 1
    }
}
