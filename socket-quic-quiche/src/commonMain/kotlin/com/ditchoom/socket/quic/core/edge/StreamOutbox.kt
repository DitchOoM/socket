@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.socket.quic.Bytes
import com.ditchoom.socket.quic.Gone
import com.ditchoom.socket.quic.NotNow
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.core.observe.Queue
import com.ditchoom.socket.quic.core.stream.WriteEnd
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A [SendOutbox] of chunks of pool memory in order. Copied bytes, read in place from the caller's buffer, join the
 * queue's own chunk while it is the last, else a new one; a value is encoded in place, into
 * that chunk when it fits, else into a fresh one ([ValueChunks.encodeIn]). The loop hands quiche each chunk's
 * bytes in place, in order, then our FIN when it was asked for, and returns every chunk to the pool once quiche took it.
 * The sender owns the tail, the loop the head. Bounded: past [OUTBOX_CAPACITY] queued bytes, its connection's
 * [SendBudget] or [SEND_SLOTS] chunks, a send is told [NotNow.WindowFull]. A value
 * is taken whole while the queue is under its bound, so it passes the bound by at most one value.
 */
@Queue
internal class StreamOutbox(
    private val host: OutboxHost,
    override val stream: QuicStreamId,
    override val gate: SenderGate,
) : ValueChunks(host.budget),
    SendOutbox,
    StarvedStream,
    MemoryHolder {
    private val state = AtomicReference<OutboxState>(OutboxState.Open)

    /** The chunk the loop freed and the sender takes next. */
    private val spare = SpareChunk()

    /** 1 while this is in its connection's line to start. */
    private val starved = AtomicInt(0)

    /** The loop only: whether the sweep visits this, and the count of the queue's last byte it saw. */
    private var watching = Watching.No
    private var seen = 0L
    private val feed = OutboxFeed(this)
    private val listener = AtomicReference<RoomListener>(NoRoomListener)

    override fun listen(room: RoomListener) = listener.store(room)

    /** A chunk the queue is done with is the sender's next, if there is no spare yet, else goes back to the pool. */
    override fun free(
        chunk: PlatformBuffer,
        used: Int,
    ) = spare.keep(host.pool, chunk, used)

    /** The queue ended: the spare goes back, and no chunk is kept after. */
    override fun freedAll() = spare.close(host.pool)

    /** Every chunk was checked for an address when it was queued. */
    override fun addressOf(chunk: PlatformBuffer): Long = checkedAddress(stream, chunk)

    override fun fresh(size: Int): PlatformBuffer {
        val wanted = maxOf(size, queued().coerceIn(OUTBOX_LEAST_CHUNK, OUTBOX_COPY_CHUNK))
        return spare.take(wanted) { host.pool.take(wanted) }
    }

    override fun asksFinAt(at: Long) {
        state.compareAndSet(OutboxState.Open, OutboxState.FinishAsked(at))
    }

    // ---- the sender ----

    /**
     * With [WriteEnd.Finish] and all fitting, the FIN is asked for at the tail after the bytes before that tail is
     * published, so it usually goes with them; a loop that sees it first holds it ([stepEnd]).
     */
    override fun queue(
        bytes: ReadBuffer,
        from: Int,
        end: WriteEnd,
    ): Queued {
        when (val open = refusal(host)) {
            is Queued.Ended -> return open
            is SendOpen.Takes -> Unit
        }
        val left = bytes.limit() - from
        if (left == 0) return if (end == WriteEnd.Finish) finishAsked() else Queued.All
        when (enter(SENDER)) {
            GateEntry.In -> Unit
            GateEntry.Closed -> return closedRefusal(host)
        }
        val before = tailCount()
        val sent =
            try {
                copyIn(bytes, from, left, end)
            } finally {
                leaveFreeing(SENDER)
            }
        if (tailCount() != before) schedule()
        return sent
    }

    /** Inside the gate: copies what the queue has room for of the [left] bytes at [from], into the open chunk first, then a new one. */
    private fun copyIn(
        bytes: ReadBuffer,
        from: Int,
        left: Int,
        end: WriteEnd,
    ): Queued {
        val joining = openRoom()
        val fits = room()
        val reach = if (slotsFree() > 0) fits else minOf(fits, joining)
        val taking = minOf(reach, left)
        if (taking <= 0) return Queued.Part
        val all = taking == left
        if (all && end == WriteEnd.Finish) state.compareAndSet(OutboxState.Open, OutboxState.FinishAsked(tailCount() + taking))
        val joined = minOf(joining, taking)
        if (joined > 0) {
            copyInto(bytes, from, openChunk(), joined)
            extend(joined)
        }
        val rest = taking - joined
        if (rest > 0) {
            val chunk = fresh(rest)
            copyInto(bytes, from + joined, chunk, rest)
            publish(chunk, rest, ChunkKind.Copies)
        }
        return if (all) Queued.All else Queued.Part
    }

    override fun <T> place(
        value: T,
        encoder: Encoder<T>,
        end: WriteEnd,
    ): Placed {
        if (encoder === Bytes && value is ReadBuffer) return placeBytes(value, end)
        val stated = encoder.stated(value)
        stated.fold({ bytes -> if (bytes > VALUE_MAX_BYTES) return Placed.TooLarge(bytes) }, {})
        when (val open = refusal(host)) {
            is Queued.Ended -> return open
            is SendOpen.Takes -> Unit
        }
        when (enter(SENDER)) {
            GateEntry.In -> Unit
            GateEntry.Closed -> return closedRefusal(host)
        }
        val placed =
            try {
                if (room() <= 0) Queued.Part else encodeIn(value, encoder, end, stated)
            } finally {
                leaveFreeing(SENDER)
            }
        if (placed === Queued.All) schedule()
        return placed
    }

    /**
     * [place] of raw bytes, [Bytes]: all or none, taken whole while the queue is under its bound as a value is, but copied
     * by address with no writer, so a send that joins allocates nothing. Bytes need not lie in one piece of memory, so
     * they fill the open chunk and go on in a new one; past [OUTBOX_CAPACITY] they get a chunk of their own.
     */
    private fun placeBytes(
        bytes: ReadBuffer,
        end: WriteEnd,
    ): Placed {
        val length = bytes.remaining()
        if (length > VALUE_MAX_BYTES) return Placed.TooLarge(length)
        when (val open = refusal(host)) {
            is Queued.Ended -> return open
            is SendOpen.Takes -> Unit
        }
        if (length == 0) return if (end == WriteEnd.Finish) finishAsked() else Queued.All
        when (enter(SENDER)) {
            GateEntry.In -> Unit
            GateEntry.Closed -> return closedRefusal(host)
        }
        val placed =
            try {
                copyWhole(bytes, length, { fresh(it) }) { at -> if (end == WriteEnd.Finish) asksFinAt(at) }
            } finally {
                leaveFreeing(SENDER)
            }
        if (placed === Queued.All) schedule()
        return placed
    }

    override fun finishAsked(): Queued.Settled {
        noteEnd(host)
        return state.askFinish(tailCount()).also { if (it === Queued.All) schedule() }
    }

    override fun resetHere() {
        if (state.settle { OutboxState.ResetHere } == StateMove.Stayed) return
        closeFreeing()
        gate.wake(this)
    }

    override fun isOpen(): Boolean = state.load() is OutboxState.Open

    override fun report(): String =
        "outbox ${reportOf(
            state.load(),
        )}, sender ${reportOf(gate.now())}, feed ${feedNow()}; " +
            counts() + " (gate bits: 1 sender in, 2 loop in, 4 closed, 8 freed, 16 feed scheduled, 32 open chunk retired, above: sends)"

    override fun queuedEver(): Long = tailCount()

    override fun ready(wants: OutboxWants): OutboxReadiness =
        readiness(
            state.load(),
            wants,
            roomy().also { if (!it && queued() == 0) waitsToStart() },
        )

    /** Nothing is queued and the connection admits nobody now: nobody's bytes will leave to wake this, so the loop is asked to. */
    private fun waitsToStart() {
        if (starved.compareAndSet(0, 1)) host.budget.starved(this)
    }

    override fun roomMayBeMade() {
        starved.store(0)
        gate.wake(this)
    }

    private fun schedule() =
        when (scheduleFeed()) {
            StateMove.Moved -> host.handToLoop(feed)
            StateMove.Stayed -> Unit
        }

    // ---- the loop's side, for its [OutboxFeed] ----

    override fun fed() {
        feedIdle()
        if (watching == Watching.No) {
            watching = Watching.Yes
            host.pool.watch(this)
        }
    }

    /** The sweep, inside: a queue with no byte queued since the last visit and none waiting gives its chunks back. */
    override fun visit(): IdleVisit {
        val tail = tailCount()
        if (tail != seen || queued() > 0) {
            seen = tail
            return IdleVisit.Holding
        }
        val emptied =
            when (loopEnters()) {
                GateEntry.Closed -> true
                GateEntry.In -> {
                    try {
                        retireIdle()
                    } finally {
                        leaveFreeing(LOOP)
                    }
                }
            }
        if (!emptied) return IdleVisit.Holding
        spare.release(host.pool)
        watching = Watching.No
        seen = 0L
        return IdleVisit.Empty
    }

    override fun stateNow(): OutboxState = state.load()

    override fun loopEnters(): GateEntry =
        enter(LOOP).also {
            if (it == GateEntry.In) chargeQueued()
        }

    /** Chunks the loop freed make room as bytes taken do, so a waiting sender is looked at. */
    override fun loopLeaves() {
        leaveFreeing(LOOP)
        gate.wake(this)
    }

    override fun headPiece(): Int = waiting()

    override fun headAt(): Long = headCount()

    override fun handed(length: Int) {
        took(length)
        gate.wake(this)
        listener.load().roomMade()
    }

    /** The sender waiting for it is woken when the loop leaves, so the queue's memory is back in the pool first. */
    override fun finTaken() = state.store(OutboxState.FinTaken)

    override fun letGo() = closeFreeing()

    override fun over(why: Gone.Over) {
        if (state.settle { OutboxState.Over(why) } == StateMove.Stayed) return
        closeFreeing()
        gate.wake(this)
    }
}
