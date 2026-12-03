@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.quic.InternalQuicApi
import com.ditchoom.socket.quic.LentBuffer
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.StreamRoom
import com.ditchoom.socket.quic.StreamRoomWait
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.core.observe.Queue
import com.ditchoom.socket.quic.core.stream.WriteEnd
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A stream's send queue, the one path a public stream's bytes take to quiche: chunks of pool memory in order. A
 * [LentBuffer] handed over is queued whole as its own chunk, with no copy; copied bytes ([trySend]) join the queue's
 * own chunk while it is the last, else a new one. The loop hands quiche each chunk's bytes in place, in order, then our
 * FIN when it was asked for, and returns every chunk to the pool once quiche took it. One sender, the call that
 * holds its [gate], and the loop: the sender owns the tail, the loop the head. Bounded: past [OUTBOX_CAPACITY] queued bytes for a copy,
 * [OUTBOX_LENT_CAPACITY] for a hand-over, or [SEND_SLOTS] chunks, a send is told [StreamSend.NotSent.WindowFull].
 */
@Queue
internal class StreamOutbox(
    private val connection: CoreConnection,
    private val stream: QuicStreamId,
) : SendChunks(),
    RoomSource {
    private val state = AtomicReference<OutboxState>(OutboxState.Open)
    private val scheduled = AtomicInt(OUTBOX_IDLE)
    private val feed = OutboxFeed(this, stream)
    private val listener = AtomicReference<RoomListener>(NoRoomListener)

    /** A send's one answer for want of room; its wait takes the sender as a call of its own, or answers room at once. */
    val full = StreamSend.NotSent.WindowFull(StreamRoomWait { policy -> gate.held({ StreamRoom.Room }) { awaitRoomHeld(policy) } })

    /** The stream's receiver, told each time the loop hands quiche queued bytes. */
    fun listen(room: RoomListener) = listener.store(room)

    /** A chunk the queue is done with goes back to the pool it came from. */
    override fun free(chunk: PlatformBuffer) = chunk.freeIfNeeded()

    /** Every chunk was checked for an address when it was queued. */
    override fun addressOf(chunk: PlatformBuffer): Long = checkedAddress(stream, chunk)

    // ---- the sender ----

    /** A buffer of at least [size] bytes from the connection's pool, for the caller to fill and hand over. */
    @OptIn(InternalQuicApi::class)
    fun lend(size: Int): LentBuffer = LentBuffer(connection.bufferFactory.allocate(size))

    /** The stream's one sender: a sending call [SenderGate.claim]s it, and only that call queues and waits here. */
    val gate = SenderGate()

    /**
     * As the sender: copies what fits of [bytes] in. With [WriteEnd.Finish] and all fitting, the FIN is asked for at the
     * tail after them before that tail is published, so it usually goes with them; a loop that sees it first holds it
     * ([stepEnd]).
     */
    fun queue(
        bytes: ReadBuffer,
        end: WriteEnd,
    ): Queued {
        when (val open = refusal()) {
            is Queued.Ended -> return open
            is SendOpen.Takes -> Unit
        }
        if (bytes.remaining() == 0) return if (end == WriteEnd.Finish) finishAsked() else Queued.All
        when (enter(SENDER)) {
            GateEntry.In -> Unit
            GateEntry.Closed -> return closedRefusal()
        }
        val before = bytes.remaining()
        val sent =
            try {
                copyIn(bytes, end)
            } finally {
                leaveFreeing(SENDER)
            }
        if (bytes.remaining() != before) schedule()
        return sent
    }

    /** Inside the gate: copies what the queue has room for, into the open chunk first, then a new one. */
    private fun copyIn(
        bytes: ReadBuffer,
        end: WriteEnd,
    ): Queued {
        val joining = openRoom()
        val fits = OUTBOX_CAPACITY - queued()
        val reach = if (slotsFree() > 0) fits else minOf(fits, joining)
        val taking = minOf(reach, bytes.remaining())
        if (taking <= 0) return Queued.Part
        val all = taking == bytes.remaining()
        if (all && end == WriteEnd.Finish) state.compareAndSet(OutboxState.Open, OutboxState.FinishAsked(tailCount() + taking))
        val joined = minOf(joining, taking)
        if (joined > 0) {
            copyInto(bytes, openChunk(), joined)
            extend(joined)
        }
        val rest = taking - joined
        if (rest > 0) {
            val chunk = connection.bufferFactory.allocate(maxOf(rest, OUTBOX_COPY_CHUNK))
            nativeOrFreed(chunk)
            copyInto(bytes, chunk, rest)
            publish(chunk, rest, ChunkKind.Copies)
        }
        return if (all) Queued.All else Queued.Part
    }

    /** As the sender: hands [lent] over whole when there is room, and [end] says whether our FIN follows its bytes. */
    fun handOver(
        lent: LentBuffer,
        end: WriteEnd,
    ): Queued {
        when (val open = refusal()) {
            is Queued.Ended -> return open
            is SendOpen.Takes -> Unit
        }
        val bytes = lent.bytes
        val length = bytes.remaining()
        if (length == 0) return handOverEmpty(lent, end)
        checkedAddress(stream, bytes)
        when (enter(SENDER)) {
            GateEntry.In -> Unit
            GateEntry.Closed -> return closedRefusal()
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

    /** Whether the direction takes bytes, else why every send is refused. */
    private fun refusal(): SendOpen {
        noteEnd()
        return when (val now = state.load()) {
            is OutboxState.Open -> SendOpen.Takes
            is OutboxState.FinishAsked, is OutboxState.FinTaken, is OutboxState.ResetHere -> Queued.FinishedHere
            is OutboxState.Over -> now
        }
    }

    /** The gate closed after the state left [OutboxState.Open]: the refusal that state says. */
    private fun closedRefusal(): Queued.Ended =
        when (val open = refusal()) {
            is Queued.Ended -> open
            is SendOpen.Takes -> Queued.FinishedHere
        }

    /** As the sender: asks for our FIN after the bytes queued before it. */
    fun finishAsked(): Queued.Settled {
        noteEnd()
        while (true) {
            when (val now = state.load()) {
                is OutboxState.Open -> if (state.compareAndSet(now, OutboxState.FinishAsked(tailCount()))) break
                is OutboxState.FinishAsked, is OutboxState.FinTaken, is OutboxState.ResetHere -> return Queued.FinishedHere
                is OutboxState.Over -> return now
            }
        }
        schedule()
        return Queued.All
    }

    /** A connection that ended ends the direction too, before anything more is queued. */
    private fun noteEnd() {
        when (val end = connection.end()) {
            is EdgeEnd.Ended -> if (state.load() !is OutboxState.Over) over(StreamSend.NotSent.ConnectionEnded(publicEndOf(end.end)))
            is EdgeEnd.Open -> Unit
        }
    }

    /** This side resets the direction: what waits in the queue is dropped and goes back to the pool. */
    fun resetHere() {
        while (true) {
            when (val now = state.load()) {
                is OutboxState.Open, is OutboxState.FinishAsked -> if (state.compareAndSet(now, OutboxState.ResetHere)) break
                is OutboxState.FinTaken, is OutboxState.ResetHere, is OutboxState.Over -> return
            }
        }
        closeFreeing()
        wake()
    }

    /** Whether the direction still takes bytes. */
    fun isOpen(): Boolean = state.load() is OutboxState.Open

    /** As the sender: suspends until the queue has room, or the direction is over, or [policy]'s deadline passes. */
    suspend fun awaitRoomHeld(policy: WritePolicy): StreamRoom = awaitFor(OutboxWants.Room, deadlineOf(policy))

    /** As the sender: suspends until quiche took our FIN, or the direction is over, or [policy]'s deadline passes. */
    suspend fun awaitFinTaken(policy: WritePolicy): StreamRoom = awaitFor(OutboxWants.FinTaken, deadlineOf(policy))

    /** Test seam: whether a sender is parked here waiting. */
    internal fun isParked(): Boolean = gate.now() is OutboxSender.Waiting

    /** The queue's state now, read for a failure's report only. */
    internal fun report(): String =
        "outbox ${reportOf(
            state.load(),
        )}, sender ${reportOf(gate.now())}, feed ${if (scheduled.load() == OUTBOX_SCHEDULED) "scheduled" else "idle"}; " +
            counts() + " (gate bits: 1 sender in, 2 loop in, 4 closed, 8 freed)"

    /** Test seam: the count the next queued byte gets. */
    internal fun queuedEver(): Long = tailCount()

    /** What a wait for [wants] answers now, if it need not wait. */
    internal fun ready(wants: OutboxWants): OutboxReadiness =
        readiness(
            state.load(),
            wants,
            OUTBOX_CAPACITY - queued() >= OUTBOX_LOW_WATER && slotsFree() >= SEND_SLOTS_LOW_WATER,
        )

    private fun schedule() = if (scheduled.compareAndSet(OUTBOX_IDLE, OUTBOX_SCHEDULED)) connection.handToLoop(feed) else Unit

    // ---- the loop's side, for its [OutboxFeed] ----

    /** The loop picked the feed up: a later send schedules it again. */
    internal fun fed() = scheduled.store(OUTBOX_IDLE)

    internal fun stateNow(): OutboxState = state.load()

    /** The loop enters the queue's memory; a closed queue is not entered. */
    internal fun loopEnters(): GateEntry = enter(LOOP)

    /** The loop leaves; chunks it freed make room as bytes taken do, so a waiting sender is looked at. */
    internal fun loopLeaves() {
        leaveFreeing(LOOP)
        wake()
    }

    /** The loop handed quiche bytes: a waiting sender and the stream's receiver are told. */
    internal fun roomMade() {
        wake()
        listener.load().roomMade()
    }

    /** quiche took our FIN; the sender waiting for it is woken when the loop leaves. */
    internal fun finTaken() = state.store(OutboxState.FinTaken)

    /** Nothing more goes: the queue's memory goes back to the pool. */
    internal fun letGo() = closeFreeing()

    internal fun over(why: StreamSend.NotSent.Over) {
        while (true) {
            val now = state.load()
            when (now) {
                is OutboxState.Open, is OutboxState.FinishAsked -> if (state.compareAndSet(now, OutboxState.Over(why))) break
                is OutboxState.FinTaken, is OutboxState.ResetHere, is OutboxState.Over -> return
            }
        }
        closeFreeing()
        wake()
    }
}
