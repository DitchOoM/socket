@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.quic.Bytes
import com.ditchoom.socket.quic.InternalQuicApi
import com.ditchoom.socket.quic.LentBuffer
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.core.observe.Queue
import com.ditchoom.socket.quic.core.stream.WriteEnd
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A [SendOutbox] of chunks of pool memory in order. A [LentBuffer] handed over is queued whole as its own chunk, with no
 * copy; copied bytes, read in place from the caller's buffer, join the queue's own chunk while it is the last, else a new one; a value is encoded in place, into
 * that chunk when it fits, else into a fresh one ([ValueChunks.encodeIn]). The loop hands quiche each chunk's
 * bytes in place, in order, then our FIN when it was asked for, and returns every chunk to the pool once quiche took it.
 * The sender owns the tail, the loop the head. Bounded: past [OUTBOX_CAPACITY] queued bytes for a copy or a value,
 * [OUTBOX_LENT_CAPACITY] for a hand-over, or [SEND_SLOTS] chunks, a send is told [StreamSend.NotSent.WindowFull]. A value
 * is taken whole while the queue is under its bound, so it passes the bound by at most one value.
 */
@Queue
internal class StreamOutbox(
    private val host: OutboxHost,
    override val stream: QuicStreamId,
    override val gate: SenderGate,
) : ValueChunks(),
    SendOutbox {
    private val state = AtomicReference<OutboxState>(OutboxState.Open)
    private val feed = OutboxFeed(this)
    private val listener = AtomicReference<RoomListener>(NoRoomListener)

    override fun listen(room: RoomListener) = listener.store(room)

    /** A chunk the queue is done with goes back to the pool it came from. */
    override fun free(chunk: PlatformBuffer) = chunk.freeIfNeeded()

    /** Every chunk was checked for an address when it was queued. */
    override fun addressOf(chunk: PlatformBuffer): Long = checkedAddress(stream, chunk)

    override fun fresh(size: Int): PlatformBuffer =
        host.bufferFactory.allocate(maxOf(size, OUTBOX_COPY_CHUNK)).also {
            nativeOrFreed(it)
            it.resetForWrite()
        }

    override fun asksFinAt(at: Long) {
        state.compareAndSet(OutboxState.Open, OutboxState.FinishAsked(at))
    }

    // ---- the sender ----

    @OptIn(InternalQuicApi::class)
    override fun lend(size: Int): LentBuffer = LentBuffer(host.bufferFactory.allocate(size))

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
        val fits = OUTBOX_CAPACITY - queued()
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
            val chunk = host.bufferFactory.allocate(maxOf(rest, OUTBOX_COPY_CHUNK))
            nativeOrFreed(chunk)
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
        val stated = encoder.wireSize(value, EncodeContext.Empty)
        when (stated) {
            is WireSize.Exact -> if (stated.bytes > VALUE_MAX_BYTES) return Placed.TooLarge(stated.bytes)
            is WireSize.BackPatch -> Unit
        }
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
                if (queued() >= OUTBOX_CAPACITY) Queued.Part else encodeIn(value, encoder, end, stated)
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

    override fun handOver(
        lent: LentBuffer,
        end: WriteEnd,
    ): Queued {
        when (val open = refusal(host)) {
            is Queued.Ended -> return open
            is SendOpen.Takes -> Unit
        }
        val bytes = lent.bytes
        val length = bytes.remaining()
        if (length == 0) return handOverEmpty(lent, end)
        checkedAddress(stream, bytes)
        when (enter(SENDER)) {
            GateEntry.In -> Unit
            GateEntry.Closed -> return closedRefusal(host)
        }
        try {
            if (queued() >= OUTBOX_LENT_CAPACITY || slotsFree() == 0) return Queued.Part
            if (end == WriteEnd.Finish) state.compareAndSet(OutboxState.Open, OutboxState.FinishAsked(tailCount() + length))
            publish(bytes, length, ChunkKind.HandedOver)
        } finally {
            leaveFreeing(SENDER)
        }
        schedule()
        return Queued.All
    }

    /** A lent buffer with no bytes: nothing to queue, so it goes back to the pool now, and our FIN is asked for if wanted. */
    private fun handOverEmpty(
        lent: LentBuffer,
        end: WriteEnd,
    ): Queued {
        if (end == WriteEnd.Finish) {
            when (val asked = finishAsked()) {
                is Queued.Ended -> return asked
                is Queued.All -> Unit
            }
        }
        lent.bytes.freeIfNeeded()
        return Queued.All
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
            counts() + " (gate bits: 1 sender in, 2 loop in, 4 closed, 8 freed, 16 feed scheduled)"

    override fun queuedEver(): Long = tailCount()

    override fun ready(wants: OutboxWants): OutboxReadiness =
        readiness(
            state.load(),
            wants,
            OUTBOX_CAPACITY - queued() >= OUTBOX_LOW_WATER && slotsFree() >= SEND_SLOTS_LOW_WATER,
        )

    private fun schedule() =
        when (scheduleFeed()) {
            StateMove.Moved -> host.handToLoop(feed)
            StateMove.Stayed -> Unit
        }

    // ---- the loop's side, for its [OutboxFeed] ----

    override fun fed() = feedIdle()

    override fun stateNow(): OutboxState = state.load()

    override fun loopEnters(): GateEntry = enter(LOOP)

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

    override fun over(why: StreamSend.NotSent.Over) {
        if (state.settle { OutboxState.Over(why) } == StateMove.Stayed) return
        closeFreeing()
        gate.wake(this)
    }
}
