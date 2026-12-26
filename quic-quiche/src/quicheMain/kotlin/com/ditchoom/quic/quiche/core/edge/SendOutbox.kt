@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.chunk.Staging
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * A stream's send queue: the one path a public stream's bytes take to quiche. The sender side is called by the sending
 * call that holds the stream's [SenderGate], except [resetHere] and [isOpen], which any thread calls; the loop side by
 * the stream's [OutboxFeed], on the loop. The queue holds no waiter: each change that may answer the sender's wait (bytes
 * taken, memory freed, our FIN taken, the direction over) calls [SenderGate.wake] on the gate it was made with, and the
 * gate asks [ready].
 */
internal interface SendOutbox : RoomSource {
    // ---- the sender ----

    /** The stream whose bytes these are. */
    val stream: QuicStreamId

    /** The stream's one-sender gate: the sender waits on it, and the queue wakes it. */
    val gate: SenderGate

    /** The connection's memory, where this stream's writes are built: asked of the queue, which has the host, so a stream holds no field for it. */
    val bufferFactory: BufferFactory

    /** The sends made in a row on the connection's streams: asked of the queue, which has the host. */
    val sentInline: InlineRun

    /** A chain to build one write in, over the connection's memory: shared by the connection's streams, not held by each. */
    fun chain(): ChainedWriteBuffer

    /** The write built in a [chain] is over and its runs were given back: a connection that ended meanwhile keeps none of them. Any thread. */
    fun chainDone()

    /** The queue's state now, in words: read for a failure's report only, never on a send. */
    fun report(): String

    /**
     * Copies what fits of [bytes] from their index [from] to their limit into the queue's own memory: the one place a
     * caller's bytes are copied in. [bytes] are read in place and never moved; [queuedEver] tells how many were taken.
     * With [WriteEnd.Finish] and all of them taken, our FIN follows them.
     */
    fun queue(
        bytes: ReadBuffer,
        from: Int,
        end: WriteEnd,
    ): Queued

    /**
     * Queues all of [bytes] from their index [from] to their limit, past the queue's bound, so a message whose caller gave up
     * after part of it was queued still finishes: what it adds is bounded by that message's own size. [Queued.All] unless the
     * direction is over ([Queued.Ended]); never [Queued.Part]. With [WriteEnd.Finish] our FIN follows them.
     */
    fun queueRest(
        bytes: ReadBuffer,
        from: Int,
        end: WriteEnd,
    ): Queued

    /**
     * Takes [chunk], native memory the caller owns and gives up, as the next queued piece, its unread bytes `[position, limit)`
     * sent from where they lie: nothing is copied. [Queued.All] when queued (the queue frees [chunk] once quiche took it);
     * anything else when it was not, [chunk] untouched and still the caller's. The default queues nothing, so the bytes are copied.
     */
    fun adopt(chunk: ReadBuffer): Queued = Queued.Part

    /** The count the next queued byte gets: moved only by the sender, so the sender reads what its queueing took. */
    fun queuedEver(): Long

    /**
     * Places [value], as [encoder] writes it, all or none: [Queued.All] when queued, with our FIN after it on
     * [WriteEnd.Finish]; [Queued.Part] when it does not fit now, nothing queued; [Placed.TooLarge] when its encoding is
     * past [VALUE_MAX_BYTES]. What [encoder] throws is rethrown unchanged, with nothing published.
     */
    fun <T> place(
        value: T,
        encoder: Encoder<T>,
        end: WriteEnd,
    ): Placed

    /** What a wait for [wants] answers now, or [OutboxReadiness.NotYet]. */
    fun ready(wants: OutboxWants): OutboxReadiness

    /** The sender's next wait's number, counted by the sender alone: a cancellation names the wait it is for. */
    fun nextWait(): Int

    /** Any thread: a wait that holds a deadline on the loop parked or was answered, so the loop arms or lets go the deadline. */
    fun waitMoved()

    /**
     * As the sender, before a try that does not suspend: what the try queues is handed to the loop by [handOff], which the
     * sender calls after it gave the sender back, so a reply the loop makes at once finds the sender free. The default hands over as it queues.
     */
    fun deferHandOff() {}

    /** As the sender, before it gives the sender back: ends the deferral; whether a [handOff] is owed. */
    fun endDeferral(): Boolean = false

    /** Hands the feed to the loop, which [endDeferral] said is owed. Any thread. */
    fun handOff() {}

    /**
     * As the call that queued, with [end], once the feed is with the loop: [sent], or why the direction is over when it ended before the
     * loop had what the call queued, so no call is told that bytes are taken which nobody will send or report.
     */
    fun settled(
        sent: Queued,
        end: WriteEnd,
    ): Queued

    /** Asks for our FIN after the bytes queued so far. */
    fun finishAsked(): Queued.Settled

    /** This side resets the direction: what waits is dropped and its memory goes back. */
    fun resetHere()

    /** Whether the direction still takes bytes. */
    fun isOpen(): Boolean

    /** The stream's receiver, told each time the loop hands quiche queued bytes. */
    fun listen(room: RoomListener)

    // ---- the loop ----

    /** The loop picked the feed up: a later send hands it over again. */
    fun fed()

    /** Where the direction stands. */
    fun stateNow(): OutboxState

    /** The loop enters the queue's memory before it reads any; a closed queue is not entered. */
    fun loopEnters(): GateEntry

    /** The loop leaves the queue's memory. */
    fun loopLeaves()

    /** The bytes at the head in one piece of memory, zero when none wait; memory quiche took all of goes back first. */
    fun headPiece(): Int

    /** The count of the head byte: the bytes quiche took so far. */
    fun headAt(): Long

    /** The address of the head byte; [headPiece] answered more than zero. */
    fun headAddress(): Long

    /** quiche took [length] bytes from the head: the sender and the stream's receiver are told of the room. */
    fun handed(length: Int)

    /** quiche took our FIN. */
    fun finTaken()

    /** Nothing more goes: the queue's memory goes back to the pool. */
    fun letGo()

    /** The direction is over for [why]: what waits is dropped and its memory goes back. */
    fun over(why: Gone.Over)

    /** The connection passed its close point: no send is taken from here, for [why], and what was queued goes on. */
    fun closing(why: Gone.Over)
}

/** What a stream's send queue takes from its connection: memory, whether the connection ended, and the loop. */
internal interface OutboxHost {
    /** The pool a queue's memory comes from. */
    val bufferFactory: BufferFactory

    /** The sends made in a row on its streams: one count for the connection, as one caller may go from stream to stream. */
    val sentInline: InlineRun

    /** A chain over [bufferFactory] to build one write in; a host that makes writes keeps one memory for all its streams. */
    fun chain(): ChainedWriteBuffer = Staging(bufferFactory).chain()

    /** Runs of a [chain] were given back, by the write that built them or by a queue that held them: a host whose memory ended frees what they left idle. */
    fun chainDone() {}

    /** Where the queue's chunks come from: [bufferFactory], or a factory of its own that is told they are send chunks ([PurposeFactory]). */
    val chunkFactory: BufferFactory get() = bufferFactory

    /**
     * The size of a stream's first copy chunk. Not a field of the outbox: one more costs the stream 4 bytes. A test that places
     * values at every offset of a whole chunk answers [OUTBOX_COPY_CHUNK].
     */
    val firstCopyChunk: Int get() = OUTBOX_FIRST_COPY_CHUNK

    /** The connection's account of what its writes were told is taken. */
    val book: SendBook

    /** How the connection stands: open, or ended and how. */
    fun end(): EdgeEnd

    /** Whether the connection passed the close point of a close, and with which end: nothing is queued from there. */
    fun closePoint(): ClosePoint

    /** Any thread: [work] runs inside the connection, on the loop. */
    fun handToLoop(work: ConnWork)

    /** Inside: the loop's clock reading the wait deadlines are armed on; a host that keeps none says 0, and a wait it holds is then never restarted by progress. */
    fun nowRaw(): Long = 0L

    /** Inside: lends [wait] a deadline [bound] from now, or [Lease.None] when the bound is infinite or the host keeps none. */
    fun armWait(
        wait: Bounded,
        bound: Duration,
        inside: Inside,
    ): Lease = Lease.None

    /** Inside: takes back what [lease] holds; returns [Lease.None]. */
    fun letWaitGo(lease: Lease): Lease = Lease.None

    /** Any thread: lets go of what [lease] holds for a wait the connection's end reaches, without keeping it for another; returns [Lease.None]. */
    fun letWaitAbandon(lease: Lease): Lease = Lease.None
}

/** What a move of the direction's state came to: this call moved it, or the state was already past it. */
internal enum class StateMove { Moved, Stayed }

/** Where a connection stands to the close point of its close. */
internal sealed interface ClosePoint {
    data object Before : ClosePoint

    /** Past it: the connection ends with [end]. */
    class Past(
        val end: ConnEnd,
    ) : ClosePoint
}

/** A connection that ended, or that is closing, ends the direction for its sender too, before anything more is queued. */
internal fun SendOutbox.noteEnd(host: OutboxHost) {
    when (val end = host.end()) {
        is EdgeEnd.Ended -> if (stateNow() !is OutboxState.Over) over(Gone.ConnectionEnded(publicEndOf(end.end)))
        is EdgeEnd.Open ->
            when (val point = host.closePoint()) {
                is ClosePoint.Before -> Unit
                is ClosePoint.Past -> closing(Gone.ConnectionEnded(publicEndOf(point.end)))
            }
    }
}

/** Whether the direction takes bytes, else why every send is refused; a connection that ended is seen first. */
internal fun SendOutbox.refusal(host: OutboxHost): SendOpen {
    noteEnd(host)
    return when (val now = stateNow()) {
        is OutboxState.Open -> SendOpen.Takes
        is OutboxState.FinishAsked, is OutboxState.FinTaken, is OutboxState.ResetHere -> Queued.FinishedHere
        is OutboxState.Closing -> if (now.was is OutboxState.FinishAsked) Queued.FinishedHere else now
        is OutboxState.Over -> now
    }
}

/** A queue that shut after its state left [OutboxState.Open]: the refusal that state says. */
internal fun SendOutbox.closedRefusal(host: OutboxHost): Queued.Ended =
    when (val open = refusal(host)) {
        is Queued.Ended -> open
        is SendOpen.Takes -> Queued.FinishedHere
    }

/** Asks for our FIN at the count [at]: [Queued.All] when this call asked, else the refusal the state says. */
internal fun AtomicReference<OutboxState>.askFinish(at: Long): Queued.Settled {
    while (true) {
        when (val now = load()) {
            is OutboxState.Open -> if (compareAndSet(now, OutboxState.FinishAsked(at))) return Queued.All
            is OutboxState.FinishAsked, is OutboxState.FinTaken, is OutboxState.ResetHere -> return Queued.FinishedHere
            is OutboxState.Closing -> return if (now.was is OutboxState.FinishAsked) Queued.FinishedHere else now
            is OutboxState.Over -> return now
        }
    }
}

/** A call the direction took before the connection's close point asks for our FIN at the count [at]: it goes past the point too. */
internal fun AtomicReference<OutboxState>.finishesAt(at: Long): StateMove {
    while (true) {
        val now = load()
        val asked =
            when (now) {
                is OutboxState.Open -> OutboxState.FinishAsked(at)
                is OutboxState.Closing ->
                    when (now.was) {
                        is OutboxState.Open -> OutboxState.Closing(now.why, OutboxState.FinishAsked(at))
                        is OutboxState.FinishAsked -> return StateMove.Stayed
                    }
                is OutboxState.FinishAsked -> return StateMove.Stayed
                is OutboxState.FinTaken, is OutboxState.ResetHere, is OutboxState.Over -> return StateMove.Stayed
            }
        if (compareAndSet(now, asked)) return StateMove.Moved
    }
}

/** Whether our FIN waits in the queue. */
internal enum class FinOwed { No, Yes }

internal fun OutboxState.finOwed(): FinOwed =
    when (this) {
        is OutboxState.FinishAsked -> FinOwed.Yes
        is OutboxState.Closing -> was.finOwed()
        is OutboxState.Open, is OutboxState.FinTaken, is OutboxState.ResetHere, is OutboxState.Over -> FinOwed.No
    }

/**
 * Moves a direction still sending to the state [to] makes, and runs [owed] when our FIN was asked for and not taken until then;
 * [StateMove.Stayed] when it had already finished, reset or ended.
 */
internal inline fun AtomicReference<OutboxState>.settle(
    owed: () -> Unit,
    to: () -> OutboxState,
): StateMove {
    while (true) {
        when (val now = load()) {
            is OutboxState.Going, is OutboxState.Closing ->
                if (compareAndSet(now, to())) {
                    if (now.finOwed() == FinOwed.Yes) owed()
                    return StateMove.Moved
                }
            is OutboxState.FinTaken, is OutboxState.ResetHere, is OutboxState.Over -> return StateMove.Stayed
        }
    }
}

/** Moves a direction still sending to [OutboxState.Closing] for [why]; [StateMove.Stayed] when it is there, or finished, reset or ended. */
internal fun AtomicReference<OutboxState>.closes(why: Gone.Over): StateMove {
    while (true) {
        when (val now = load()) {
            is OutboxState.Going -> if (compareAndSet(now, OutboxState.Closing(why, now))) return StateMove.Moved
            is OutboxState.Closing, is OutboxState.FinTaken, is OutboxState.ResetHere, is OutboxState.Over -> return StateMove.Stayed
        }
    }
}

/**
 * A factory that counts what its buffers are for, which sizes cannot tell: a read at the first read size is as large as a
 * stream's first send chunk. A connection takes its send chunks from [chunks], every other buffer from the factory itself.
 * Only a test's counting factory is one.
 */
internal interface PurposeFactory : BufferFactory {
    /** The view that makes send chunks. */
    val chunks: BufferFactory
}
