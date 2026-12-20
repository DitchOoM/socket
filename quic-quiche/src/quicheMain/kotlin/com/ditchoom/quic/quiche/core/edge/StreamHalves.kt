@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.io.Deadline
import com.ditchoom.io.WriteResult
import com.ditchoom.io.loop.CallerSide
import com.ditchoom.io.loop.Published
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamSide
import com.ditchoom.quic.StreamPriority
import com.ditchoom.quic.quiche.core.conn.Arrival
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.currentCoroutineContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** Where a caller's sending on a stream stands. */
private enum class Sending {
    Open,

    /** A write that ends this half is out: whether it ended it is known once it answers. */
    Finishing,

    /** A finish came while a finishing write was out: our FIN goes once that write answers, if it left the half open. */
    FinishAsked,

    Finished,
    Reset,
}

/** Where a caller's receiving on a stream stands. */
private enum class Receiving { Open, Closed }

/** What [ReceiveHalf.stop] did: told the peer to stop now, or found the half closed already. */
internal enum class Stopping { Now, Already }

/**
 * The sending half of a stream of a [CoreConnection]: what a send-only stream is, and half of a bidirectional one. It
 * writes, ends with our FIN, or resets; it cannot read.
 */
@CallerSide
internal class SendHalf(
    internal val connection: CoreConnection,
    val id: QuicStreamId,
) : OpHolder<WriteAnswer, WriteOp>() {
    /** The connection's write policy. */
    val writePolicy: Deadline get() = connection.writePolicy

    private val use = AtomicReference(Sending.Open)

    private fun idleOp(): WriteOp = idleWork { connection.newWriteOp(id, it) }

    /** Whether this half still takes bytes: neither finished nor reset. */
    fun isOpen(): Boolean = use.load() == Sending.Open

    /**
     * Writes what quiche takes now of [buffer], at least one byte, waiting at most [deadline] for room. A write answers
     * in its caller's one suspend frame, and a write of a few hundred bytes or fewer allocates no answer.
     */
    suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult {
        if (use.load() != Sending.Open) raise(Raised.StreamClosed(id, QuicStreamSide.Write), QuicCloseCircumstance.Ended)
        val address = addressOf(buffer)
        if (buffer.remaining() == 0) return WriteResult.NothingToWrite
        val op = connection.submittedBytes(idleOp(), id, buffer, address, WriteEnd.More, deadline)
        try {
            return when (val answer = op.settled()) {
                is WriteAnswer.Written -> WriteResult.Wrote.of(op.taken(), buffer.remaining())
                is WriteAnswer.Failed -> raiseFailure(answer.failure, answer.during)
                is WriteAnswer.Cancelled -> raiseCancelled(currentCoroutineContext())
            }
        } finally {
            op.finished()
        }
    }

    /**
     * Writes every byte of [buffer] and ends this half with the last of them, in one send when quiche takes them all: a
     * request that fits a datagram is one datagram. A write after it fails as after [finish]. A failure after quiche
     * took part of the bytes resets this half and answers [Finished.Cut]; one before quiche took any byte raises and
     * leaves the half open, so a later [finish] sends the FIN.
     */
    suspend fun writeAndFinish(
        buffer: ReadBuffer,
        deadline: Duration,
    ): Finished {
        val address = addressOf(buffer)
        if (!use.compareAndSet(Sending.Open, Sending.Finishing)) {
            raise(Raised.StreamClosed(id, QuicStreamSide.Write), QuicCloseCircumstance.Ended)
        }
        val op =
            if (buffer.remaining() == 0) {
                connection.submittedFin(idleOp(), id, deadline)
            } else {
                connection.submittedBytes(idleOp(), id, buffer, address, WriteEnd.Finish, deadline)
            }
        return finishing(op)
    }

    /**
     * Ends this half with our FIN. A half already finished or reset is left as it is; one whose finishing write is out
     * gets its FIN once that write answers, unless the write ended the half itself.
     */
    suspend fun finish() {
        if (use.compareAndSet(Sending.Open, Sending.Finishing)) {
            finishing(connection.submittedFin(idleOp(), id, deadlineOf(writePolicy)))
        } else {
            use.compareAndSet(Sending.Finishing, Sending.FinishAsked)
        }
    }

    /**
     * Waits for [op], a write that ends this half, while it is [Sending.Finishing]; the half then stands where quiche
     * left it. Inline, so a finish waits in its caller's suspend frame.
     */
    private suspend inline fun finishing(op: WriteOp): Finished {
        try {
            return op.finishAnswer()
        } finally {
            val fin = op.fin()
            op.finished()
            settled(fin)
        }
    }

    /** A write may go: this half is open, else the write raises. */
    internal fun writable() {
        if (use.load() != Sending.Open) raise(Raised.StreamClosed(id, QuicStreamSide.Write), QuicCloseCircumstance.Ended)
    }

    /** This half after a finishing write answered; a [finish] that came meanwhile left the FIN to it, which goes now. */
    internal fun settled(fin: Fin) {
        val after =
            when (fin) {
                Fin.Taken -> Sending.Finished
                Fin.Cut -> Sending.Reset
                Fin.Open -> Sending.Open
            }
        if (use.compareAndSet(Sending.Finishing, after)) return
        if (!use.compareAndSet(Sending.FinishAsked, if (fin == Fin.Open) Sending.Finished else after)) return
        when (fin) {
            Fin.Open -> connection.finishAlone(id)
            Fin.Taken, Fin.Cut -> Unit
        }
    }

    internal fun addressOf(buffer: ReadBuffer): Long =
        NativeBytes.addressing(buffer, { it }, { raise(Raised.NotNative(id, buffer), QuicCloseCircumstance.Ended) })

    /**
     * Resets this half with [code] once the [queued] bytes its callers queued are acknowledged (or after the write bound):
     * what a cancelled block does to a stream it did not finish. A half already finished, finishing or reset is left alone.
     */
    fun resetAfterAcked(
        code: QuicAppErrorCode,
        queued: Long,
        release: Runnable,
    ) {
        if (use.compareAndSet(Sending.Open, Sending.Reset)) connection.resetSendingAfterAcked(id, code, queued, release)
    }

    /**
     * Sets how this half's bytes are scheduled. A finished half may still hold bytes quiche has not sent, so it is scheduled
     * as before; a reset half sends nothing more.
     */
    fun reprioritize(priority: StreamPriority) {
        when (use.load()) {
            Sending.Reset -> Unit
            Sending.Open, Sending.Finishing, Sending.FinishAsked, Sending.Finished -> connection.prioritizeSending(id, priority)
        }
    }

    /** Resets this half with [code] (RESET_STREAM), finished or not; once only. */
    fun reset(code: QuicAppErrorCode) {
        if (use.exchange(Sending.Reset) != Sending.Reset) connection.resetSending(id, code)
    }
}

/**
 * The receiving half of a stream of a [CoreConnection]: what a stream the peer opened to send only is, and half of a
 * bidirectional one. It reads, lets go of what is left, or tells the peer to stop; it cannot write.
 */
@Published
internal class ReceiveHalf(
    internal val connection: CoreConnection,
    val id: QuicStreamId,
    val readPolicy: Deadline,
    maxFrameBytes: ByteCount = DEFAULT_MAX_FRAME_BYTES,
) {
    // Held as an Int: a Long field would grow the object a stream allocates by 8 bytes, and no frame is larger than an Int.
    private val frameBytes = maxFrameBytes.toIntClamped()

    /** The most unread bytes the stream keeps, and the largest message its `receive` takes by default. */
    val maxFrameBytes: ByteCount get() = frameBytes.bytes

    private val use = AtomicReference(Receiving.Open)
    internal val streamReads = StreamReads()

    fun isOpen(): Boolean = use.load() == Receiving.Open

    /** The next chunk, in its caller's one suspend frame. */
    suspend fun read(deadline: Duration): Outcome<ReadBuffer> = resultOf(take(deadline), currentCoroutineContext())

    /** One [read] with its answer as a value. Inline, so the public stream's read is the one suspend frame. */
    suspend inline fun take(deadline: Duration): ReadAnswer {
        readable()
        return connection.reading(id, deadline, streamReads, currentCoroutineContext()).taken()
    }

    /** A read may go: this half is open, else the read raises. */
    internal fun readable() {
        if (use.load() == Receiving.Closed) raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
    }

    /** Reads no more: what still arrives is dropped, and the peer is not told to stop. */
    fun close() {
        if (use.exchange(Receiving.Closed) == Receiving.Open) connection.abandon(id)
    }

    /** Reads no more and tells the peer to stop sending with [code] (STOP_SENDING), unless this half was closed already. */
    fun stop(code: QuicAppErrorCode): Stopping {
        if (use.exchange(Receiving.Closed) != Receiving.Open) return Stopping.Already
        connection.stopReading(id, code)
        return Stopping.Now
    }
}

/** A bidirectional stream: a [send] half and a [receive] half of the same id. */
internal class BidiStream(
    val send: SendHalf,
    val receive: ReceiveHalf,
) {
    val id: QuicStreamId get() = send.id
}

/** A stream the peer opened, as this side may use it, and whether it arrived before the handshake completed. */
internal sealed interface IncomingStream {
    class Bidirectional(
        val stream: BidiStream,
        val arrival: Arrival,
    ) : IncomingStream

    /** The peer opened it to send only: this side only reads it. */
    class ReceiveOnly(
        val receive: ReceiveHalf,
        val arrival: Arrival,
    ) : IncomingStream
}

/** The stream's id, whichever its shape. */
internal val IncomingStream.id: QuicStreamId
    get() =
        when (this) {
            is IncomingStream.Bidirectional -> stream.id
            is IncomingStream.ReceiveOnly -> receive.id
        }
