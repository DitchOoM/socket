package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.Confined
import com.ditchoom.quic.quiche.core.observe.OpId
import com.ditchoom.quic.quiche.core.observe.OpKind
import com.ditchoom.quic.quiche.core.observe.OpMark
import com.ditchoom.quic.quiche.core.stream.QUICHE_ERR_DONE
import com.ditchoom.quic.quiche.core.stream.QUICHE_ERR_STREAM_STOPPED
import com.ditchoom.quic.quiche.core.stream.Retry
import com.ditchoom.quic.quiche.core.stream.Sender
import com.ditchoom.quic.quiche.core.stream.ShutdownSide
import com.ditchoom.quic.quiche.core.stream.Side
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.Streams
import com.ditchoom.quic.quiche.core.stream.Waiter
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.stream.code
import com.ditchoom.quic.quiche.core.stream.peer
import com.ditchoom.quic.quiche.core.stream.sender
import com.ditchoom.transport.BytesWritten
import kotlinx.coroutines.isActive
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration

/** What a write hands quiche: our FIN alone with a length of zero, or the caller's bytes at a native address. */
private sealed interface Carry {
    data object Fin : Carry

    /** The write op's [BytesCarrier], made by its first write of bytes and loaded again for each later one. */
    class Loaded(
        val bytes: BytesCarrier,
    ) : Carry
}

/**
 * The caller's bytes: [buffer] at [address], where it stood at [start] when the caller handed it over, and whether they
 * end our side with the last of them ([end]).
 */
@Confined
private class BytesCarrier {
    var buffer: ReadBuffer = ReadBuffer.EMPTY_BUFFER
        private set
    var address = 0L
        private set
    var end = WriteEnd.More
        private set
    var start = 0
        private set

    fun load(
        buffer: ReadBuffer,
        address: Long,
        end: WriteEnd,
    ) {
        this.buffer = buffer
        this.address = address
        this.end = end
        start = buffer.position()
    }

    /** Lets go of the caller's buffer. */
    fun clear() {
        buffer = ReadBuffer.EMPTY_BUFFER
    }
}

/**
 * Writes what quiche takes now of the caller's bytes, at least one, and moves the buffer's position past them; or
 * sends our FIN with no bytes. Bytes that end our side are all written, the FIN going with the last of them: every
 * send offers quiche the FIN, and quiche keeps it only with a send that took every byte offered. Waits parked on the
 * stream while quiche can take nothing.
 *
 * The connection lands the answer in the write's [Hand], so answering allocates nothing, and every answer lands inside
 * the connection after its last touch of the caller's buffer. A cancelled caller is answered once the connection has
 * taken the write back, so a caller that resumed, however it resumed, owns its buffer again.
 *
 * Inside the connection only, except [answer] (the caller) and the job watch.
 */
@Confined
internal class WriteOp(
    private val stream: QuicStreamId,
    private val connection: CoreConnection,
) : HandedWork<WriteAnswer>(),
    Waiter,
    Bounded,
    WriteShelved {
    private val conn: Conn get() = connection.conn
    private val deadlines: OpDeadlines get() = connection.deadlines
    private var carry: Carry = Carry.Fin
    private var bound: Duration = Duration.ZERO
    internal var caller: CoroutineContext = EmptyCoroutineContext
        private set
    private var id = OpId(0)

    /** This operation's mark in its connection's trail. */
    internal val mark: OpMark get() = id.of(OpKind.Write)

    private var lease: Lease = Lease.None
    private var fin = Fin.Open

    // ---- the caller's side ----

    /** Starts a write of [buffer] at [address] for [caller]: this work is the caller's until [finished]. */
    fun armBytes(
        buffer: ReadBuffer,
        address: Long,
        end: WriteEnd,
        bound: Duration,
        caller: CoroutineContext,
    ): WriteOp {
        val loaded =
            when (val kept = carry) {
                is Carry.Loaded -> kept
                is Carry.Fin -> Carry.Loaded(BytesCarrier()).also { carry = it }
            }
        loaded.bytes.load(buffer, address, end)
        return armed(bound, caller)
    }

    /** Starts a write of our FIN alone for [caller]. */
    fun armFin(
        bound: Duration,
        caller: CoroutineContext,
    ): WriteOp {
        carry = Carry.Fin
        return armed(bound, caller)
    }

    private fun armed(
        bound: Duration,
        caller: CoroutineContext,
    ): WriteOp {
        this.bound = bound
        this.caller = caller
        fin = Fin.Open
        id = conn.ops.id()
        arm()
        return this
    }

    /**
     * The caller, once it read all it needs of the answer: the write lets go of the caller's buffer and waits on its
     * half's next write. Nothing of the connection touches it from here.
     */
    fun finished() {
        when (val kept = carry) {
            is Carry.Loaded -> kept.bytes.clear()
            is Carry.Fin -> Unit
        }
        caller = EmptyCoroutineContext
        answerTaken()
    }

    /**
     * The write's result once the connection answered it; a write answered while it ran in place does not suspend. While
     * it waits, a cancellation of the caller's job asks the connection to take the write back.
     */
    suspend fun answer(): BytesWritten {
        val armed = turn()
        return resultOf(noted(awaited(caller) { withdraw(armed) }))
    }

    /** The caller, resumed with [answer]: the write's trail records it. */
    internal fun noted(answer: WriteAnswer): WriteAnswer = answer.also { conn.ops.took(mark, stream.id, it, taken()) }

    /** The cancelling thread: the connection takes the write of [of] back from inside, and answers it there. */
    internal fun withdraw(of: Turn) = conn.submit(Withdraw(of), CallerPlace.HandToLoop)

    /**
     * The write's own answer, for a caller that reports it as a value; a cancelled caller raises as [answer] does.
     * Inline, so it runs in its caller's suspend frame and makes none of its own.
     */
    suspend inline fun settled(): WriteAnswer {
        val armed = turn()
        val answer = noted(awaited(caller) { withdraw(armed) })
        return if (caller.isActive && answer !is WriteAnswer.Cancelled) answer else raiseCancelled(caller)
    }

    private fun resultOf(answer: WriteAnswer): BytesWritten =
        when (answer) {
            is WriteAnswer.Written -> if (caller.isActive) BytesWritten(taken()) else raiseCancelled(caller)
            is WriteAnswer.Failed -> raiseFailure(answer.failure, answer.during)
            is WriteAnswer.Cancelled -> raiseCancelled(caller)
        }

    /**
     * The answer of a write that ends our side: every byte and the FIN, or cut short after quiche took part of the bytes.
     * A failure before quiche took any byte, and a cancellation, raise as [answer] does. Inline, so it runs in its
     * caller's suspend frame and makes none of its own.
     */
    suspend inline fun finishAnswer(): Finished {
        val armed = turn()
        return finished(noted(awaited(caller) { withdraw(armed) }))
    }

    /** The caller, resumed with [answer] to a write that ends our side: what [finishAnswer] gives. */
    internal fun finished(answer: WriteAnswer): Finished =
        when (answer) {
            is WriteAnswer.Written -> if (caller.isActive) Finished.All(taken()) else raiseCancelled(caller)
            is WriteAnswer.Failed ->
                when (fin) {
                    Fin.Cut -> Finished.Cut(taken(), answer.failure)
                    Fin.Open, Fin.Taken -> raiseFailure(answer.failure, answer.during)
                }
            is WriteAnswer.Cancelled -> raiseCancelled(caller)
        }

    /** Where the write left our side, read once it answered: the connection sets it before it lands any answer. */
    fun fin(): Fin = fin

    /** The bytes quiche took of this write, once it answered. */
    internal fun taken(): Int =
        when (val kept = carry) {
            is Carry.Loaded -> kept.bytes.buffer.position() - kept.bytes.start
            is Carry.Fin -> 0
        }

    // ---- the connection's side, inside ----

    override fun run(inside: Inside) =
        guarded({ failed(it, inside.streams) }) {
            when (val state = inside.streams.state) {
                is Streams.Ended -> return connectionEnded(state.end)
                is Streams.Live -> Unit
            }
            if (!caller.isActive) return settle(WriteAnswer.Cancelled)
            if (attempt(inside.streams) == Retry.Again) {
                inside.streams.entry(stream).parkWriter(this)
                lease = deadlines.arm(this, bound, inside)
                conn.ops.parked(mark, stream.id, bound)
            }
        }

    override fun retry(table: StreamTable): Retry {
        var answer = Retry.Settled
        guarded({ failed(it, table) }) {
            if (!caller.isActive) {
                lease = deadlines.disarm(lease)
                cut(table)
                return@guarded settle(WriteAnswer.Cancelled)
            }
            answer = attempt(table)
        }
        return answer
    }

    override fun connectionEnded(end: ConnEnd) {
        lease = deadlines.disarm(lease)
        settle(WriteAnswer.Failed(Raised.ConnEnded(end), QuicCloseCircumstance.Ended))
    }

    override fun gone(end: ConnEnd) = connectionEnded(end)

    private fun attempt(table: StreamTable): Retry {
        val send =
            when (val sender = table.sender()) {
                is Streams.Open -> sender.send
                is Sender.Refused -> {
                    lease = deadlines.disarm(lease)
                    cut(table)
                    settle(WriteAnswer.Failed(sender.why.raised(), QuicCloseCircumstance.Ended))
                    return Retry.Settled
                }
            }
        val answer =
            when (val kept = carry) {
                is Carry.Loaded -> {
                    val bytes = kept.bytes
                    val at = bytes.buffer.position()
                    val length = bytes.buffer.remaining()
                    send.send(stream, bytes.address + at, length, bytes.end).also {
                        if (it.code() > 0) bytes.buffer.position(at + it.code())
                    }
                }
                is Carry.Fin -> send.send(stream, 0L, 0, WriteEnd.Finish)
            }
        val taken = answer.code()
        return when {
            taken > 0 -> took(table)
            taken == 0 && carry is Carry.Fin -> took(table)
            taken == 0 || taken == QUICHE_ERR_DONE -> waitWritable(table)
            else -> {
                val peer = answer.peer()
                if (taken == QUICHE_ERR_STREAM_STOPPED) table.stopped(stream)
                settle(WriteAnswer.Failed(Raised.WriteRefused(stream, taken, peer), QuicCloseCircumstance.Ended))
                Retry.Settled
            }
        }
    }

    /** quiche took bytes, or our FIN alone: the write is answered, unless bytes that end our side are left. */
    private fun took(table: StreamTable): Retry =
        when (val kept = carry) {
            is Carry.Fin -> finished(table)
            is Carry.Loaded ->
                when (kept.bytes.end) {
                    WriteEnd.More -> written()
                    WriteEnd.Finish -> if (kept.bytes.buffer.remaining() == 0) finished(table) else waitWritable(table)
                }
        }

    private fun finished(table: StreamTable): Retry {
        table.sendEnded(stream, Side.Finished)
        fin = Fin.Taken
        return written()
    }

    /**
     * A write that ends our side stops after quiche took part of its bytes and before the last: the peer would read the
     * part as the whole, so our side is reset instead.
     */
    private fun cut(table: StreamTable) {
        val kept = carry
        if (kept !is Carry.Loaded || kept.bytes.end == WriteEnd.More || fin != Fin.Open || taken() == 0) return
        table.io.shutdown(stream, ShutdownSide.Write, table.io.cutCode.value)
        table.sendEnded(stream, Side.Reset(table.io.cutCode))
        fin = Fin.Cut
    }

    private fun waitWritable(table: StreamTable): Retry {
        table.wantWritable(stream)
        return Retry.Again
    }

    private fun written(): Retry {
        settle(WriteAnswer.Written)
        return Retry.Settled
    }

    /**
     * Lands [answer]; one that comes after another is dropped, and none holds anything to free. The deadline is let go
     * first: once the answer lands the caller may run this work again, so nothing here is touched after it.
     */
    private fun settle(answer: WriteAnswer) {
        lease = deadlines.disarm(lease)
        hand.answer(answer, conn.ops, mark, stream.id)
    }

    private fun failed(
        failure: Exception,
        table: StreamTable,
    ) {
        lease = deadlines.disarm(lease)
        cut(table)
        settle(WriteAnswer.Failed(Raised.Thrown(failure), QuicCloseCircumstance.Ended))
    }

    /** Inside: the bound passed while the write still waited parked. */
    fun expired(inside: Inside) {
        if (inside.streams.writerOf(stream) !== this) return
        lease = deadlines.disarm(lease)
        inside.streams.unpark(stream, this)
        cut(inside.streams)
        settle(WriteAnswer.Failed(OpFailure.DeadlinePassed(bound), QuicCloseCircumstance.Ended))
    }

    /** Takes back a write whose caller was cancelled, then answers it: from here the source is the caller's alone. */
    private inner class Withdraw(
        private val of: Turn,
    ) : ConnWork() {
        override fun run(inside: Inside) {
            if (!inFlight(of)) return
            inside.streams.unpark(stream, this@WriteOp)
            lease = deadlines.disarm(lease)
            cut(inside.streams)
            settle(WriteAnswer.Cancelled)
        }

        override fun gone(end: ConnEnd) {
            if (inFlight(of)) settle(WriteAnswer.Cancelled)
        }
    }
}

/** What a stream's send half keeps for its next write: nothing, or a write op of its own that finished. */
internal sealed interface WriteShelved {
    data object Empty : WriteShelved
}
