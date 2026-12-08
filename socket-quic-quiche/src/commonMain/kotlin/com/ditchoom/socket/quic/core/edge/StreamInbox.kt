@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.QuicStreamReceiver
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.asEnd
import com.ditchoom.socket.quic.core.conn.ConnWork
import com.ditchoom.socket.quic.core.conn.Inside
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.observe.Queue
import com.ditchoom.socket.quic.core.sched.HandlerSite
import com.ditchoom.socket.quic.core.sched.QueuedOnce
import com.ditchoom.socket.quic.core.stream.Retry
import com.ditchoom.socket.quic.core.stream.StreamTable
import com.ditchoom.socket.quic.core.stream.Waiter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Hands a stream's bytes to its [receiver] on the connection's handler [lane]: the loop reads everything quiche holds
 * for the stream into one buffer ([LentBytes.ROOM] bytes, or all the reads before kept), hands it to the lane, and
 * reads nothing more until the receiver returned. So a receiver slow to return keeps the stream's flow-control window
 * shut, and the bytes held for it are bounded by the window and this buffer. The lane gives the stream back to the loop
 * after each call.
 *
 * A receiver takes what it can, as the buffer's position says; the rest stays in the buffer and is offered again,
 * first in the next call: at once when the receiver took some, else with the next bytes that arrive or once the
 * stream's own send queue makes room (a reply the queue could not take). Until the held bytes are taken, the buffer's
 * room is what the loop reads into, so a receiver that takes nothing holds the peer back.
 *
 * A stream read before starts with what those reads kept, copied once into the buffer, and with the end they met.
 *
 * The loop owns the buffer while no delivery is out, the lane while one is; the hand-offs between them ([InboxTurn])
 * order the two. A busy stream keeps its buffer, which starts at [LentBytes.START] and grows fourfold while reads fill
 * it; the connection's sweep ([IdleSweep]) takes it back, with nothing held, once no byte arrived for a period, so an
 * idle stream holds none.
 */
@Queue
internal class StreamInbox(
    private val connection: InboxHost,
    private val stream: QuicStreamId,
    private val lane: CoroutineDispatcher,
    private val receiver: QuicStreamReceiver,
    private val failedCode: com.ditchoom.socket.quic.QuicAppErrorCode,
    before: InboxBefore = InboxBefore.Nothing,
) : ConnWork(),
    Waiter,
    RoomListener,
    MemoryHolder {
    private val storage = EdgeRoom(connection.pool)

    /** The loop only: whether the sweep visits this, and whether bytes arrived since its last visit. */
    private var watching = Watching.No
    private var arrived = Arrival.Quiet
    private val turn = AtomicReference<InboxTurn>(InboxTurn.Loops)

    private val pace = AtomicReference(InboxPace.Moving)

    /** Written by the loop before a delivery goes to the lane, and by the lane in it; the hand-offs order the two. */
    private var start = 0
    private var held = 0
    private var length = 0
    private var ending: InboxEnding = InboxEnding.Not

    /** Inside only: the reads whose kept bytes this has yet to take. */
    private var before = before
    private val deliver = Runnable { deliverOnLane() }

    /** The read-again work, queued at most once: the lane hands it after each call and the loop when send room is made. */
    private val again = QueuedOnce<ConnWork>(Again(), connection::handToLoop)

    override fun run(inside: Inside) {
        takeOver(inside.streams)
        when (ending) {
            // The reads before met the stream's end: what they kept and the end are delivered, and quiche has no more.
            is InboxEnding.With -> {
                drain(inside.streams)
                return
            }
            is InboxEnding.Not -> Unit
        }
        val entry = inside.streams.entry(stream)
        when (drain(inside.streams)) {
            Retry.Again -> entry.parkReader(this)
            Retry.Settled -> inside.streams.collect(entry)
        }
    }

    override fun retry(table: StreamTable): Retry = drain(table)

    /** Takes what the reads before kept, and the end they met: the first call's bytes, and the end after them. */
    private fun takeOver(table: StreamTable) {
        val reads =
            when (val now = before) {
                is InboxBefore.Reads -> now.inbox
                is InboxBefore.Nothing -> return
            }
        before = InboxBefore.Nothing
        val kept = reads.keptCount()
        // A receive may have grown the reads' buffer for a frame and left part of it: this one holds all it kept.
        storage.ready(maxOf(kept, storage.room))
        val into = storage.held()
        into.setLimit(storage.room)
        into.position(0)
        held = reads.passTo(into)
        storage.wrote(held)
        table.unpark(stream, reads)
        when (val met = reads.endMet()) {
            is ReadEnd.Open -> Unit
            is ReadEnd.Ended ->
                ending =
                    when (val answer = met.answer) {
                        is ReadNext.Ended -> InboxEnding.With(answer.end)
                        is ReadNext.Lent, is ReadNext.Held, is ReadNext.Unmet, is ReadNext.DeadlinePassed, is ReadNext.Closed,
                        is ReadNext.Busy, is ReadNext.Refused,
                        -> InboxEnding.With(ScopedRead.End.ConnectionEnded(publicEndOf(ConnEnd.Released)))
                    }
        }
    }

    /** Reads what quiche holds after the held bytes and hands both to the lane, unless a delivery is still out. */
    private fun drain(table: StreamTable): Retry {
        if (turn.load() !is InboxTurn.Loops) return Retry.Again
        if (ending is InboxEnding.Not) {
            storage.ready()
            if (watching == Watching.No) {
                watching = Watching.Yes
                connection.pool.watch(this)
            }
        }
        var room = storage.room
        if (start > 0 && start + held > room - room / 4) compact()
        var end = start + held
        while (ending is InboxEnding.Not) {
            // A full buffer with more to come is grown, never past [LentBytes.ROOM]: a bulk stream is there in two reads.
            if (end == room && !storage.isFull()) {
                storage.grow(start, end - start)
                end -= start
                start = 0
                room = storage.room
            }
            if (room - end <= 0) break
            val read = table.recvInto(stream, storage.address + end, room - end) { ending = it }
            end += read
            if (read == 0) break
        }
        val fresh = end - start - held
        storage.wrote(end)
        if (fresh > 0) arrived = Arrival.Came
        length = held + fresh
        val ended = ending !is InboxEnding.Not
        val moving = pace.load() == InboxPace.Moving
        if (fresh > 0 || (ended && held == 0) || (moving && (held > 0 || ended))) {
            if (turn.compareAndSet(InboxTurn.Loops, InboxTurn.Lanes)) lane.dispatch(HandlerSite.Unnamed, deliver)
        }
        return if (ended) Retry.Settled else Retry.Again
    }

    /** Moves the held bytes to the buffer's start, so the room after them is whole again. */
    private fun compact() {
        val lent = storage.held()
        lent.setLimit(storage.room)
        for (i in 0 until held) {
            val b = lent.get(start + i)
            lent.position(i)
            lent.writeByte(b)
        }
        start = 0
    }

    override fun connectionEnded(end: ConnEnd) {
        // What the reads before kept is not delivered after the connection's end: their buffer goes back.
        when (val now = before) {
            is InboxBefore.Reads -> now.inbox.dropPassed()
            is InboxBefore.Nothing -> Unit
        }
        before = InboxBefore.Nothing
        val met = ScopedRead.End.ConnectionEnded(publicEndOf(end))
        while (true) {
            when (val now = turn.load()) {
                is InboxTurn.Loops ->
                    if (turn.compareAndSet(now, InboxTurn.LanesLast(met))) {
                        return lane.dispatch(HandlerSite.Unnamed, Runnable { tellEnd(met) })
                    }
                is InboxTurn.Lanes -> if (turn.compareAndSet(now, InboxTurn.LanesLast(met))) return
                is InboxTurn.LanesLast, is InboxTurn.Over -> return
            }
        }
    }

    override fun gone(end: ConnEnd) = connectionEnded(end)

    // ---- the lane ----

    /**
     * Hands the receiver what the loop read after what it held, keeps what the receiver left, then the end once nothing
     * is held, else gives the stream back to the loop.
     */
    private fun deliverOnLane() {
        if (length > 0) {
            val lent = storage.held()
            lent.setLimit(start + length)
            lent.position(start)
            pace.store(InboxPace.InCall)
            var returned = InboxReturned.No
            try {
                receiver.onBytes(lent)
                returned = InboxReturned.Yes
            } finally {
                when (returned) {
                    InboxReturned.Yes -> Unit
                    InboxReturned.No -> {
                        // A receiver that throws gives the stream up: the peer is told to stop, and nothing more is called.
                        connection.stopReading(stream, failedCode)
                        letGo()
                    }
                }
            }
            val taken = (lent.position() - start).coerceIn(0, length)
            held = length - taken
            start = if (held == 0) 0 else start + taken
            // Room made during a call that took nothing turned InCall into RoomInCall: the held bytes move.
            if (taken > 0 || held == 0 || !pace.compareAndSet(InboxPace.InCall, InboxPace.Stalled)) pace.store(InboxPace.Moving)
        }
        when (val now = ending) {
            is InboxEnding.With ->
                if (held == 0) return tellEnd(now.end)
            is InboxEnding.Not -> Unit
        }
        when (val now = turn.compareAndExchange(InboxTurn.Lanes, InboxTurn.Loops)) {
            is InboxTurn.LanesLast -> return tellEnd(now.end)
            is InboxTurn.Loops, is InboxTurn.Lanes, is InboxTurn.Over -> Unit
        }
        // A receiver that took none waits for new bytes, which wake the parked reader, or for send room ([roomMade]).
        if (pace.load() == InboxPace.Moving) again.hand()
    }

    /**
     * The stream's send queue made room: held bytes a stalled receiver could not reply to are offered again, and room
     * made while a call is out is kept, so a call that then takes nothing does not wait for room already made.
     */
    fun roomMade() {
        while (true) {
            when (val now = pace.load()) {
                InboxPace.Stalled -> if (pace.compareAndSet(now, InboxPace.Moving)) return again.hand()
                InboxPace.InCall -> if (pace.compareAndSet(now, InboxPace.RoomInCall)) return
                InboxPace.Moving, InboxPace.RoomInCall -> return
            }
        }
    }

    /** The receiver's last call: what is still held is dropped. */
    private fun tellEnd(end: ScopedRead.End) {
        receiver.onEnd(end.asEnd())
        letGo()
    }

    /** The sweep, inside: with no delivery out, nothing held and no byte since the last visit, the buffer goes back. */
    override fun visit(): IdleVisit {
        val visit =
            when (turn.load()) {
                is InboxTurn.Over -> IdleVisit.Empty
                is InboxTurn.Lanes, is InboxTurn.LanesLast -> IdleVisit.Holding
                is InboxTurn.Loops ->
                    if (!storage.isHeld()) {
                        IdleVisit.Empty
                    } else if (held > 0 || arrived.also { arrived = Arrival.Quiet } == Arrival.Came) {
                        IdleVisit.Holding
                    } else {
                        storage.giveBack()
                        IdleVisit.Empty
                    }
            }
        if (visit == IdleVisit.Empty) watching = Watching.No
        return visit
    }

    private fun letGo() {
        turn.store(InboxTurn.Over)
        storage.giveBack()
        connection.receiverLeft()
    }

    /** Back inside after a delivery: reads what quiche held meanwhile, since no new datagram may come to wake the reader. */
    private inner class Again : ConnWork() {
        override fun run(inside: Inside) {
            again.running()
            if (drain(inside.streams) == Retry.Settled) inside.streams.unpark(stream, this@StreamInbox)
        }

        /** The connection ended before it ran: the receiver hears the end, once, whoever else saw the end. */
        override fun gone(end: ConnEnd) = this@StreamInbox.connectionEnded(end)
    }
}
