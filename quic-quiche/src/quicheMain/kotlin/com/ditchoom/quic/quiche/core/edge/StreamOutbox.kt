@file:OptIn(ExperimentalAtomicApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.loop.Queue
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.transport.InternalSocketApi
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A [SendOutbox] of chunks of pool memory in order. Copied bytes, read in place from the caller's buffer, join the
 * queue's own chunk while it is the last, else a new one; a value is encoded in place, into
 * that chunk when it fits, else into a fresh one ([ValueChunks.encodeIn]). The loop hands quiche each chunk's
 * bytes in place, in order, then our FIN when it was asked for, and returns every chunk to the pool once quiche took it.
 * The sender owns the tail, the loop the head. Bounded: past [OUTBOX_CAPACITY] queued bytes or [SEND_SLOTS] chunks, a
 * send is told [NotNow.WindowFull]. A value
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
    private val feed = OutboxFeed(this, host)
    private val listener = AtomicReference<RoomListener>(NoRoomListener)

    override val sentInline: InlineRun get() = host.sentInline

    override val bufferFactory: BufferFactory get() = host.bufferFactory

    override fun chain(): ChainedWriteBuffer = host.chain()

    override fun chainDone() = host.chainDone()

    override fun listen(room: RoomListener) = listener.store(room)

    /** A chunk the queue is done with goes back to the pool it came from; an adopted run may be the last of a write that left before. */
    override fun free(chunk: ReadBuffer) {
        chunk.freeIfNeeded()
        host.chainDone()
    }

    /** Every chunk was checked for an address when it was queued. */
    override fun addressOf(chunk: ReadBuffer): Long = checkedAddress(stream, chunk)

    /**
     * The size of the chunk after the [slotsQueued] ones so far, for [size] bytes or more: small for a stream's first,
     * doubling to [OUTBOX_COPY_CHUNK]. It follows the count of chunks queued, so the stream carries no field for it.
     */
    private fun nextCopyChunk(size: Int): Int = maxOf(size, copyChunkAfter(host.firstCopyChunk, slotsQueued()))

    override fun fresh(size: Int): PlatformBuffer {
        val chunk = host.chunkFactory.allocate(nextCopyChunk(size).bytes)
        nativeOrFreed(chunk)
        // The chunk is the sender's from here: one that cannot be made ready goes back before the throw leaves.
        var ready = false
        try {
            chunk.resetForWrite()
            ready = true
        } finally {
            if (!ready) chunk.freeIfNeeded()
        }
        return chunk
    }

    override fun over(
        taken: Long,
        left: Long,
    ) {
        host.book.dropped(stream, taken, left)
    }

    override fun refused(left: Long) = host.book.refused(left)

    override fun asksFinAt(at: Long) {
        if (state.finishesAt(at) == StateMove.Moved) host.book.finAsked()
    }

    // ---- the sender ----

    /**
     * [block], which queues, inside the gate and in the connection's book: the call is in the book before it looks at the close
     * point, so a close either refuses it or waits for what it queues, and it leaves with the bytes it queued. A call after one that
     * was refused does not come into the book: no close waits for it, and the loop is told nothing.
     */
    private inline fun <R : Placed> entered(
        refused: (Queued.Ended) -> Nothing,
        block: () -> R,
    ): R {
        if (state.load() !is OutboxState.Open) refused(closedRefusal(host))
        val before = tailCount()
        host.book.begins()
        try {
            when (val open = refusal(host)) {
                is Queued.Ended -> refused(open)
                is SendOpen.Takes -> Unit
            }
            when (enter(SENDER)) {
                GateEntry.In -> Unit
                GateEntry.Closed -> refused(closedRefusal(host))
            }
            return try {
                block()
            } finally {
                leaveFreeing(SENDER)
            }
        } finally {
            val queued = tailCount() - before
            host.book.accepted(queued)
            // A close that saw this call at work waits for it, and nothing else would tell the loop that it queued nothing.
            if (queued > 0L || host.closePoint() is ClosePoint.Past) schedule()
        }
    }

    override fun settled(
        sent: Queued,
        end: WriteEnd,
    ): Queued {
        if (sent !== Queued.All && sent !== Queued.Part) return sent
        if (lostBytes()) return closedRefusal(host)
        val now = state.load()
        return if (end == WriteEnd.Finish && sent === Queued.All && now is OutboxState.Over) now else sent
    }

    /** No bytes to queue: our FIN alone with [WriteEnd.Finish], else whether the direction takes any. */
    private fun nothing(end: WriteEnd): Queued =
        when (end) {
            WriteEnd.Finish -> finishAsked()
            WriteEnd.More ->
                when (val open = refusal(host)) {
                    is Queued.Ended -> open
                    is SendOpen.Takes -> Queued.All
                }
        }

    /**
     * With [WriteEnd.Finish] and all fitting, the FIN is asked for at the tail after the bytes before that tail is
     * published, so it usually goes with them; a loop that sees it first holds it ([stepEnd]).
     */
    override fun queue(
        bytes: ReadBuffer,
        from: Int,
        end: WriteEnd,
    ): Queued {
        val left = bytes.limit() - from
        if (left == 0) return nothing(end)
        return settled(entered({ return it }) { copyIn(bytes, from, left, end) }, end)
    }

    override fun queueRest(
        bytes: ReadBuffer,
        from: Int,
        end: WriteEnd,
    ): Queued {
        val length = bytes.limit() - from
        if (length <= 0) return nothing(end)
        val placed =
            entered({ return it }) {
                if (bytes.nativeMemoryAccess == null) host.bufferFactory.copiedAcross(length)
                copyPast(bytes, from, length, { fresh(it) }) { at -> if (end == WriteEnd.Finish) asksFinAt(at) }
            }
        return settled(placed, end)
    }

    override fun adopt(chunk: ReadBuffer): Queued {
        if (chunk.nativeMemoryAccess == null) return Queued.Part
        val length = chunk.remaining()
        if (length == 0) return Queued.Part
        // Whole or not at all, as a value is: it passes the bound by at most itself, and needs a slot of its own.
        // A chunk it took is the queue's, whatever becomes of the direction: not the caller's to free, so [settled] is the caller's to ask.
        return entered({ return it }) {
            if (queued() >= OUTBOX_CAPACITY || slotsFree() == 0) {
                Queued.Part
            } else {
                publishOwn(chunk, length)
                Queued.All
            }
        }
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
        // A managed caller buffer crosses into native memory here: counted, and told to a strict test's factory.
        if (bytes.nativeMemoryAccess == null) host.bufferFactory.copiedAcross(taking)
        val all = taking == left
        if (all && end == WriteEnd.Finish) asksFinAt(tailCount() + taking)
        val joined = minOf(joining, taking)
        if (joined > 0) {
            joinOpen(bytes, from, joined)
        }
        val rest = taking - joined
        if (rest > 0) {
            val chunk = fresh(rest)
            // The chunk is the sender's until the queue has it: a copy or a publish that throws gives it back here.
            var queued = false
            try {
                copyInto(bytes, from + joined, chunk, rest)
                publishCopy(chunk, rest)
                queued = true
            } finally {
                if (!queued) chunk.freeIfNeeded()
            }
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
        val before = tailCount()
        val placed = entered({ return it }) { if (queued() >= OUTBOX_CAPACITY) Queued.Part else encodeIn(value, encoder, end, stated) }
        // An empty value with our FIN queued no byte, so nothing told the loop of the FIN.
        if (placed === Queued.All && end == WriteEnd.Finish && tailCount() == before) schedule()
        return if (placed is Queued) settled(placed, end) else placed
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
        if (length == 0) return nothing(end)
        return settled(
            entered({ return it }) { copyWhole(bytes, length, { fresh(it) }) { at -> if (end == WriteEnd.Finish) asksFinAt(at) } },
            end,
        )
    }

    override fun finishAsked(): Queued.Settled {
        if (state.load() !is OutboxState.Open) return closedRefusal(host)
        host.book.begins()
        val asked =
            try {
                noteEnd(host)
                state.askFinish(tailCount()).also { if (it === Queued.All) host.book.finAsked() }
            } finally {
                host.book.accepted(0L)
            }
        if (asked === Queued.All || host.closePoint() is ClosePoint.Past) schedule()
        val now = state.load()
        return if (asked === Queued.All && now is OutboxState.Over) now else asked
    }

    override fun resetHere() {
        ends({ host.book.finOver() }) { OutboxState.ResetHere }
    }

    override fun isOpen(): Boolean = state.load() is OutboxState.Open

    override fun report(): String =
        "outbox ${reportOf(
            state.load(),
        )}, sender ${reportOf(gate.now())}, feed ${feedNow()}; " +
            counts() + " (gate bits: 1 sender in, 2 loop in, 4 closed, 8 freed, 16 feed scheduled, 32 closer in)"

    override fun queuedEver(): Long = tailCount()

    override fun ready(wants: OutboxWants): OutboxReadiness =
        readiness(
            state.load(),
            wants,
            OUTBOX_CAPACITY - queued() >= OUTBOX_LOW_WATER && slotsFree() >= SEND_SLOTS_LOW_WATER,
        )

    /** A bounded wait parked, or was answered off the loop: the feed runs to arm its deadline or let it go. */
    override fun waitMoved() = handNow()

    // Written by the sender alone, which the gate hands from one holder to the next: 0 hands at once, 1 defers, 2 defers and owes a hand-off.
    private var deferral = 0

    override fun deferHandOff() {
        deferral = 1
    }

    override fun endDeferral(): Boolean {
        val owed = deferral == 2
        deferral = 0
        return owed
    }

    override fun handOff() = handNow()

    private fun schedule() {
        if (deferral == 0) handNow() else deferral = 2
    }

    private fun handNow() =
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
        gate.wakeOnLoop(this)
    }

    override fun headPiece(): Int = waiting()

    override fun headAt(): Long = headCount()

    override fun handed(length: Int) {
        took(length)
        host.book.taken(length)
        gate.wakeOnLoop(this)
        listener.load().roomMade()
    }

    /** The sender waiting for it is woken when the loop leaves, so the queue's memory is back in the pool first. */
    override fun finTaken() {
        state.settle({ host.book.finOver() }) { OutboxState.FinTaken }
    }

    override fun letGo() = closeFreeing()

    override fun over(why: Gone.Over) = ends({ finOverFor(why) }) { OutboxState.Over(why) }

    /**
     * The direction ends as [to] says, [finOwed] with our FIN still waiting. Between the move of the state and the close of the queue
     * another thread finds the direction over and nothing in the book, so a report waits for that ([SendBook.ending]).
     */
    private inline fun ends(
        finOwed: () -> Unit,
        to: () -> OutboxState,
    ) {
        val moved =
            host.book.ending {
                state.settle(finOwed, to).also { if (it == StateMove.Moved) closeFreeing() }
            }
        if (moved == StateMove.Moved) {
            gate.wake(this)
            // No room is to be waited for any more: a receiver that holds bytes until there is some is asked again.
            listener.load().roomMade()
        }
    }

    /** Our FIN was asked for and goes no more: a peer that stopped the stream waits for no end, any other never learns of ours. */
    private fun finOverFor(why: Gone.Over) =
        when (why) {
            is Gone.PeerStopped -> host.book.finOver()
            is Gone.Finished, is Gone.ConnectionEnded -> host.book.finDropped(stream, headCount())
        }

    override fun closing(why: Gone.Over) {
        if (state.closes(why) == StateMove.Moved) gate.wake(this)
    }
}
