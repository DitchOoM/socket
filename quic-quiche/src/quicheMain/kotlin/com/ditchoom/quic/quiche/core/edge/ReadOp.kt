package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.loop.Confined
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.HeldTake
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.Landed
import com.ditchoom.quic.quiche.core.observe.OpId
import com.ditchoom.quic.quiche.core.observe.OpKind
import com.ditchoom.quic.quiche.core.observe.OpMark
import com.ditchoom.quic.quiche.core.observe.delivered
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
    private val deadlines: OpDeadlines,
    private val conn: Conn,
    private val edge: EdgeState,
    private val streamReads: StreamReads,
    reuse: Reuse,
) : HandedWork<ReadAnswer>(reuse),
    Waiter,
    Bounded {
    private var asked = streamReads.chunk
    private var spare: Spare = Spare.None

    /** Whose idle buffers [spare] belongs with, so a buffer given back goes where it belongs. */
    private var home: IdleHome = IdleHome.Own
    private var lease: Lease = Lease.None
    private var bound: Duration = Duration.ZERO
    private var id = OpId(0)

    private val idle get() = edge.reads

    /** This operation's mark in its connection's trail. */
    internal val mark: OpMark get() = id.of(OpKind.Read)

    // ---- the caller's side ----

    /**
     * Starts a read that waits at most [bound] for the caller that owns this read: its buffer is taken now, on the
     * caller's thread. The read is the caller's until its answer is taken.
     */
    fun arm(
        bound: Duration,
        factory: BufferFactory,
    ): ReadOp {
        this.bound = bound
        asked = streamReads.chunk
        home = idle.homeOf(factory)
        spare = idle.take(asked.bytes, factory)
        id = conn.ops.id()
        arm()
        return this
    }

    /**
     * The read's result once the connection answered it; a read answered while it ran in place does not suspend. The
     * caller's job is watched while the read waits.
     */
    suspend fun answer(): Outcome<ReadBuffer> {
        val context = currentCoroutineContext()
        val answer = awaited(context)
        conn.ops.took(mark, stream.id, answer)
        try {
            when (answer) {
                is ReadAnswer.Data -> streamReads.read(asked, answer.buffer.remaining())
                is ReadAnswer.Reset -> streamReads.reset.met(answer.code)
                is ReadAnswer.End, is ReadAnswer.Failed, is ReadAnswer.Cancelled -> Unit
            }
            return resultOf(answer, context)
        } finally {
            finished()
        }
    }

    /**
     * [answer] with the read's own answer as it is, for a caller that reports failures as values. Inline, so it runs in
     * its caller's suspend frame and makes none of its own.
     */
    suspend inline fun taken(): ReadAnswer {
        val context = currentCoroutineContext()
        return took(awaited(context), context)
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
            finished()
        }
    }

    /** The caller took the answer: the stream's read count moves, and this read can run the stream's next. */
    private fun finished() {
        answerTaken()
        edge.returned(stream)
    }

    /** Any thread: whether the caller still has to take bytes this read handed it. */
    override fun inHand(): InHand = if (hand.current() is ReadAnswer.Data) InHand.Yes else InHand.No

    /** The cancelling thread: the connection takes the read of [of] back from inside, and answers it Cancelled there. */
    internal fun cancelled(of: Turn) = conn.submit(Withdraw(of), CallerPlace.HandToLoop)

    override fun withdrawn(of: Turn) = cancelled(of)

    // ---- the connection's side, inside ----

    override fun run(inside: Inside): Unit =
        guarded(::failed) {
            when (val state = inside.streams.state) {
                is Streams.Ended -> return connectionEnded(state.end)
                is Streams.Live -> Unit
            }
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
            answer = attempt(table, table.entry(stream))
        }
        return answer
    }

    /** The connection ended first: the read gets what the end held for its stream, or the close. */
    override fun connectionEnded(end: ConnEnd) {
        lease = deadlines.abandon(lease)
        release()
        settle(
            when (val held = edge.take(stream)) {
                is HeldTake.Bytes -> ReadAnswer.Data(held.buffer)
                is HeldTake.Busy -> ReadAnswer.Failed(Raised.ReadInProgress(stream), QuicCloseCircumstance.Ended)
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
                more = { read -> if (read == 0) hold(into) else data(table, into, read, false) },
                last = { read ->
                    entry.finished()
                    if (read == 0) discard(table, ReadAnswer.End) else data(table, into, read, true)
                },
                nothingYet = { hold(into) },
                gone = {
                    buffer.freeNativeMemory()
                    settle(ReadAnswer.Failed(Raised.ConnEnded(ConnEnd.Released), QuicCloseCircumstance.Released))
                },
                reset = { code ->
                    entry.receiveEnded(Side.Reset(code))
                    discard(table, ReadAnswer.Reset(code))
                },
                error = { code ->
                    buffer.freeNativeMemory()
                    settle(ReadAnswer.Failed(Raised.ReadRefused(stream, code), QuicCloseCircumstance.Ended))
                },
            )
        return answer
    }

    /** Hands [read] bytes to the caller; until the caller takes them, an end counts the stream as unread. */
    private fun data(
        table: StreamTable,
        into: ReadAnswer.Data,
        read: Int,
        fin: Boolean,
    ): Retry {
        table.io.facts.delivered(stream.id, read, fin)
        into.buffer.position(0)
        into.buffer.setLimit(read)
        spare = Spare.None
        lease = deadlines.disarm(lease)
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
    private fun discard(
        table: StreamTable,
        result: ReadAnswer,
    ): Retry {
        if (result is ReadAnswer.End) table.io.facts.delivered(stream.id, 0, true)
        release()
        return settle(result)
    }

    /**
     * Hands [result] to the caller; a caller cancelled first never sees it, so the buffer of a [ReadAnswer.Data] is freed.
     * The read lets go of what it holds first: once the answer lands the caller may run this read again, so nothing here
     * is touched after it.
     */
    private fun settle(result: ReadAnswer): Retry {
        spare = Spare.None
        lease = deadlines.disarm(lease)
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
            is ReadAnswer.Data -> idle.keep(held, home)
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

    /** Takes back the read of one turn whose caller was cancelled, then answers it; a read answered or run again since is left alone. */
    private inner class Withdraw(
        private val of: Turn,
    ) : ConnWork() {
        override fun run(inside: Inside) {
            if (!inFlight(of)) return
            unpark(inside.streams)
            release()
            settle(ReadAnswer.Cancelled)
        }

        override fun gone(end: ConnEnd) {
            if (!inFlight(of)) return
            lease = deadlines.abandon(lease)
            release()
            settle(ReadAnswer.Cancelled)
        }
    }
}
