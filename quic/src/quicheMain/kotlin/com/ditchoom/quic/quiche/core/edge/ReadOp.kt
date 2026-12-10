package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.HeldTake
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.Confined
import com.ditchoom.quic.quiche.core.observe.Landed
import com.ditchoom.quic.quiche.core.observe.OpKind
import com.ditchoom.quic.quiche.core.observe.OpMark
import com.ditchoom.quic.quiche.core.stream.InHand
import com.ditchoom.quic.quiche.core.stream.Retry
import com.ditchoom.quic.quiche.core.stream.Side
import com.ditchoom.quic.quiche.core.stream.StreamEntry
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.Streams
import com.ditchoom.quic.quiche.core.stream.Waiter
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * Reads the next chunk, sized by [streamReads], into a buffer the caller's thread takes from [idle] or [factory] when it makes
 * the read; the caller owns a returned buffer. First runs as work inside the connection, then waits parked on its
 * stream until data, its deadline, its caller's cancellation or the connection's end.
 *
 * Whoever runs the read, the loop included, allocates nothing: the buffer and its answer come with the read. The
 * connection lands the answer in the read's [Hand] and the caller makes the [Outcome<ReadBuffer>] on its own thread. The caller's
 * job is watched while it waits: a cancellation that comes first resumes the caller at once and hands the read back to
 * the connection, and a caller whose job is cancelled after the answer frees the buffer it never returned.
 *
 * Inside the connection only, except [answer] (the caller) and the job watch.
 */
@Confined
internal class ReadOp(
    private val stream: QuicStreamId,
    private val bound: Duration,
    private val deadlines: OpDeadlines,
    private val conn: Conn,
    private val edge: EdgeState,
    factory: BufferFactory,
    private val streamReads: StreamReads,
) : ConnWork(),
    Waiter,
    Bounded {
    private val idle = edge.reads
    private val asked = streamReads.chunk
    private var spare: Spare = idle.take(asked.bytes, factory)
    private var lease: Lease = Lease.None
    internal val hand = Hand<ReadAnswer>()
    private val id = conn.ops.id()

    /** This operation's mark in its connection's trail. */
    internal val mark: OpMark get() = id.of(OpKind.Read)

    // ---- the caller's side ----

    /**
     * The read's result once the connection answered it; a read answered while it ran in place does not suspend. The
     * caller's job is watched while the read waits.
     */
    suspend fun answer(): Outcome<ReadBuffer> {
        val context = currentCoroutineContext()
        val answer = hand.await(context) { cancelled() }
        conn.ops.took(mark, stream.id, answer)
        try {
            when (answer) {
                is ReadAnswer.Data -> streamReads.read(asked, answer.buffer.remaining())
                is ReadAnswer.Reset -> streamReads.reset.met(answer.code)
                is ReadAnswer.End, is ReadAnswer.Failed, is ReadAnswer.Cancelled -> Unit
            }
            return resultOf(answer, context)
        } finally {
            hand.taken()
            edge.returned(stream)
        }
    }

    /**
     * [answer] with the read's own answer as it is, for a caller that reports failures as values. Inline, so it runs in
     * its caller's suspend frame and makes none of its own.
     */
    suspend inline fun taken(): ReadAnswer {
        val context = currentCoroutineContext()
        return took(hand.await(context) { cancelled() }, context)
    }

    /** The caller, once [answer] landed for its read: the stream's read count moves, and the answer is the caller's. */
    internal fun took(
        answer: ReadAnswer,
        context: CoroutineContext,
    ): ReadAnswer {
        conn.ops.took(mark, stream.id, answer)
        try {
            when (answer) {
                is ReadAnswer.Data -> streamReads.read(asked, answer.buffer.remaining())
                is ReadAnswer.Reset -> streamReads.reset.met(answer.code)
                is ReadAnswer.End, is ReadAnswer.Failed, is ReadAnswer.Cancelled -> Unit
            }
            return liveOr(answer, context)
        } finally {
            hand.taken()
            edge.returned(stream)
        }
    }

    /** Any thread: whether the caller still has to take bytes this read handed it. */
    override fun inHand(): InHand = if (hand.current() is ReadAnswer.Data) InHand.Yes else InHand.No

    /**
     * The cancelling thread: a read not answered yet is answered Cancelled and handed back to the connection,
     * ahead of anything its caller does once it resumes.
     */
    internal fun cancelled() {
        hand.answer(ReadAnswer.Cancelled, conn.ops, mark, stream.id) { conn.submit(Withdraw(), CallerPlace.HandToLoop) }
    }

    // ---- the connection's side, inside ----

    override fun run(inside: Inside): Unit =
        guarded(::failed) {
            when (val state = inside.streams.state) {
                is Streams.Ended -> return connectionEnded(state.end)
                is Streams.Live -> Unit
            }
            if (hand.landed(ReadAnswer.Cancelled)) return release()
            if (inside.streams.isSpent(stream)) {
                release()
                settle(ReadAnswer.End)
                return
            }
            val entry = inside.streams.entry(stream)
            if (attempt(inside.streams, entry) == Retry.Again) {
                entry.parkReader(this)
                lease = deadlines.arm(this, bound, inside)
                conn.ops.parked(mark, stream.id, bound)
            } else {
                inside.streams.collect(entry)
            }
        }

    override fun retry(table: StreamTable): Retry {
        var answer = Retry.Settled
        guarded(::failed) {
            if (hand.landed(ReadAnswer.Cancelled)) {
                lease = deadlines.disarm(lease)
                return@guarded release()
            }
            answer = attempt(table, table.entry(stream))
            if (answer == Retry.Settled) lease = deadlines.disarm(lease)
        }
        return answer
    }

    /** The connection ended first: the read gets what the end held for its stream, or the close. */
    override fun connectionEnded(end: ConnEnd) {
        lease = deadlines.disarm(lease)
        release()
        settle(
            when (val held = edge.take(stream)) {
                is HeldTake.Bytes -> ReadAnswer.Data(held.buffer)
                is HeldTake.Finished -> ReadAnswer.End
                is HeldTake.Reset -> ReadAnswer.Reset(held.code)
                is HeldTake.Closed -> ReadAnswer.Failed(Raised.ConnEnded(end), QuicCloseCircumstance.Ended)
            },
        )
    }

    override fun gone(end: ConnEnd) = connectionEnded(end)

    private fun attempt(
        table: StreamTable,
        entry: StreamEntry,
    ): Retry {
        if (entry.received is Side.Finished) {
            release()
            return settle(ReadAnswer.End)
        }
        // The read holds its buffer until it settles; one that settled holds none and is not run again.
        val into =
            when (val held = spare) {
                is Spare.None -> return Retry.Settled
                is ReadAnswer.Data -> held
            }
        val buffer = into.buffer
        val address =
            NativeBytes.addressing(buffer, { it }) {
                buffer.freeNativeMemory()
                spare = Spare.None
                return settle(ReadAnswer.Failed(Raised.NotNative(stream, buffer), QuicCloseCircumstance.Ended))
            }
        val room = buffer.limit()
        val answer =
            table.io.recv(stream, address, room).fold(
                more = { read -> if (read == 0) hold(into) else data(into, read) },
                last = { read ->
                    entry.finished()
                    if (read == 0) discard(ReadAnswer.End) else data(into, read)
                },
                nothingYet = { hold(into) },
                gone = {
                    buffer.freeNativeMemory()
                    settle(ReadAnswer.Failed(Raised.ConnEnded(ConnEnd.Released), QuicCloseCircumstance.Released))
                },
                reset = { code ->
                    entry.receiveEnded(Side.Reset(code))
                    discard(ReadAnswer.Reset(code))
                },
                error = { code ->
                    buffer.freeNativeMemory()
                    settle(ReadAnswer.Failed(Raised.ReadRefused(stream, code), QuicCloseCircumstance.Ended))
                },
            )
        if (answer == Retry.Settled) spare = Spare.None
        return answer
    }

    /** Hands [read] bytes to the caller; until the caller takes them, an end counts the stream as unread. */
    private fun data(
        into: ReadAnswer.Data,
        read: Int,
    ): Retry {
        into.buffer.position(0)
        into.buffer.setLimit(read)
        when (hand.answer(into, conn.ops, mark, stream.id)) {
            Landed.First -> edge.handed.add(stream, this)
            Landed.Late -> into.buffer.freeIfNeeded()
        }
        return Retry.Settled
    }

    /** Parks on [into]; a retry that finds nothing again holds the same buffer and answer and allocates nothing. */
    private fun hold(into: ReadAnswer.Data): Retry {
        spare = into
        return Retry.Again
    }

    /** Ends the read with [result], its buffer unused. */
    private fun discard(result: ReadAnswer): Retry {
        release()
        return settle(result)
    }

    /** Hands [result] to the caller; a caller cancelled first never sees it, so the buffer of a [ReadAnswer.Data] is freed. */
    private fun settle(result: ReadAnswer): Retry {
        when (hand.answer(result, conn.ops, mark, stream.id)) {
            Landed.First -> Unit
            Landed.Late ->
                when (result) {
                    is ReadAnswer.Data -> result.buffer.freeIfNeeded()
                    is ReadAnswer.End, is ReadAnswer.Reset, is ReadAnswer.Failed, is ReadAnswer.Cancelled -> Unit
                }
        }
        return Retry.Settled
    }

    /** Lets go of the buffer the read holds, unused: the connection keeps it for its next read, since handing it back to a pool allocates. */
    private fun release() {
        when (val held = spare) {
            is Spare.None -> Unit
            is ReadAnswer.Data -> idle.keep(held)
        }
        spare = Spare.None
    }

    private fun failed(failure: Exception) {
        lease = deadlines.disarm(lease)
        release()
        settle(ReadAnswer.Failed(Raised.Thrown(failure), QuicCloseCircumstance.Ended))
    }

    private fun unpark(table: StreamTable) = table.unpark(stream, this)

    /** Inside: the bound passed while the read still waited parked. */
    fun expired(inside: Inside) {
        if (inside.streams.readerOf(stream) !== this) return
        lease = deadlines.disarm(lease)
        unpark(inside.streams)
        release()
        settle(ReadAnswer.Failed(OpFailure.DeadlinePassed(bound), QuicCloseCircumstance.Ended))
    }

    private inner class Withdraw : ConnWork() {
        override fun run(inside: Inside) {
            unpark(inside.streams)
            lease = deadlines.disarm(lease)
            release()
        }

        override fun gone(end: ConnEnd) = Unit
    }
}
