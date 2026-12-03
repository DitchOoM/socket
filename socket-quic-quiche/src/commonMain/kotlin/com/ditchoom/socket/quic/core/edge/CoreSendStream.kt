@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.quic.LentBuffer
import com.ditchoom.socket.quic.LentSend
import com.ditchoom.socket.quic.QuicAbortCodes
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.QuicStreamSide
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamRoom
import com.ditchoom.socket.quic.StreamRoomWait
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.quic.core.stream.WriteEnd
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Where a caller's sending on a public stream stands: a failure that ended it is what every later call answers. */
private sealed interface Verdict {
    data object Writing : Verdict

    class Failed(
        val why: StreamWrite.NotWritten,
    ) : Verdict
}

/**
 * A [SendHalf] as the public [QuicSendStream]: one mechanism, the stream's [SendOutbox], which sends pool memory in
 * place. [lend] and the [LentBuffer] sends hand a buffer over whole; [trySend] and [tryFinish] copy bytes into the
 * outbox's own memory; the suspending calls are them in a loop with the [gate]'s waits. Every sending call holds the
 * [gate] from call to return, and answers SenderBusy at once while another holds it. Every outcome of a write is a
 * value, and a failure stays.
 */
@Published
internal class CoreSendStream(
    connection: CoreConnection,
    private val half: SendHalf,
    private val codes: QuicAbortCodes,
) : QuicSendStream {
    /** The stream's send queue; its receive direction listens to it for room. */
    val outbox: SendOutbox = StreamOutbox(connection, half.id, SenderGate())

    /** The stream's one sender: a sending call [SenderGate.claim]s it, and only that call queues and waits. */
    val gate: SenderGate get() = outbox.gate

    /** A send's one answer for want of room; its wait takes the sender as a call of its own, or answers room at once. */
    val full =
        StreamSend.NotSent.WindowFull(StreamRoomWait { policy -> gate.held({ StreamRoom.Room }) { outbox.awaitRoom(policy) } })

    private val verdict = AtomicReference<Verdict>(Verdict.Writing)

    override val id: QuicStreamId get() = half.id
    override val writePolicy: WritePolicy get() = half.writePolicy

    override fun trySend(bytes: ReadBuffer): StreamSend = gate.held({ SENDER_BUSY }) { outbox.queue(bytes, WriteEnd.More).answer(full) }

    override fun tryFinish(): StreamSend = gate.held({ SENDER_BUSY }) { outbox.finishAsked().answer(full) }

    /** [trySend] of [lastBytes] that asks for our FIN in the same step, so the loop hands quiche both at once. */
    override fun tryFinish(lastBytes: ReadBuffer): StreamSend =
        gate.held({ SENDER_BUSY }) { outbox.queue(lastBytes, WriteEnd.Finish).answer(full) }

    override fun <T> trySend(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
    ): StreamSend = gate.held({ SENDER_BUSY }) { outbox.place(value, encoder, end.writeEnd()).answer(full) }

    override suspend fun <T> send(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
        policy: WritePolicy,
    ): StreamWrite =
        gate.held({ WRITE_BUSY }) {
            when (val now = verdict.load()) {
                is Verdict.Failed -> return@held now.why
                is Verdict.Writing -> currentCoroutineContext().ensureActive()
            }
            when (val sent = outbox.placeWaiting(value, encoder, end.writeEnd(), policy)) {
                is ValueWritten.Taken -> if (end == SendEnd.Finish) finished(policy) else StreamWrite.Written
                is ValueWritten.TooLarge -> StreamWrite.NotWritten.TooLarge(sent.needed, VALUE_MAX_BYTES)
                is ValueWritten.DeadlinePassed -> cut(0)
                is ValueWritten.Over -> notWritten(sent.why, 0)
            }
        }

    /** Not a send: the buffer is the caller's until it hands it over. */
    override fun lend(size: Int): LentBuffer = outbox.lend(size)

    override fun trySend(lent: LentBuffer): LentSend =
        gate.held({ lentBusy(lent) }) { outbox.handOver(lent, WriteEnd.More).lent(lent, full) }

    override fun tryFinish(lent: LentBuffer): LentSend =
        gate.held({ lentBusy(lent) }) { outbox.handOver(lent, WriteEnd.Finish).lent(lent, full) }

    override suspend fun send(
        lent: LentBuffer,
        policy: WritePolicy,
    ): LentSend = handOverFirst(lent, policy, WriteEnd.More)

    override suspend fun sendAndFinish(
        lent: LentBuffer,
        policy: WritePolicy,
    ): LentSend = handOverFirst(lent, policy, WriteEnd.Finish)

    /**
     * Takes the sender and queues [bytes]; a write the queue takes whole at once gives the sender back here and never
     * makes the waiting loop's frame. Otherwise the sender passes, held, to [queuedReleasing].
     */
    override suspend fun write(
        bytes: ReadBuffer,
        end: SendEnd,
        policy: WritePolicy,
    ): StreamWrite {
        if (end == SendEnd.Finish) return writeAndFinish(bytes, policy)
        if (gate.claim() == SenderClaim.Busy) return WRITE_BUSY
        when (val now = verdict.load()) {
            is Verdict.Failed -> {
                gate.release()
                return now.why
            }
            is Verdict.Writing -> Unit
        }
        val start = bytes.position()
        if (gate.firstTry({ it !== Queued.All }) { outbox.queue(bytes, WriteEnd.More) } === Queued.All) return StreamWrite.Written
        return queuedReleasing(bytes, policy, start)
    }

    /** [queued] as the sender, which it gives back on its way out. */
    private suspend fun queuedReleasing(
        buffer: ReadBuffer,
        policy: WritePolicy,
        start: Int,
    ): StreamWrite =
        try {
            queued(buffer, policy, WriteEnd.More, start)
        } finally {
            gate.release()
        }

    /**
     * As the sender: queues all of [buffer], waiting for room as it must; with [WriteEnd.Finish] our FIN goes in the step
     * that queues its last bytes. [start] is where [buffer] stood when the caller handed it over.
     */
    private suspend fun queued(
        buffer: ReadBuffer,
        policy: WritePolicy,
        end: WriteEnd,
        start: Int = buffer.position(),
    ): StreamWrite {
        when (val now = verdict.load()) {
            is Verdict.Failed -> return now.why
            is Verdict.Writing -> Unit
        }
        while (true) {
            when (val sent = outbox.queue(buffer, end)) {
                is Queued.All -> return StreamWrite.Written
                is Queued.Ended -> return over(sent.why(), start, buffer)
                is Queued.Part ->
                    when (val room = outbox.awaitRoom(policy)) {
                        is StreamRoom.Room -> Unit
                        is StreamRoom.DeadlinePassed -> return cut(buffer.position() - start)
                        is StreamRoom.Over -> return over(room.why, start, buffer)
                    }
            }
        }
    }

    override suspend fun writeAndFinish(
        buffer: ReadBuffer,
        policy: WritePolicy,
    ): StreamWrite =
        gate.held({ WRITE_BUSY }) {
            val written = queued(buffer, policy, WriteEnd.Finish)
            if (written !is StreamWrite.Written) return@held written
            finished(policy)
        }

    override suspend fun finish(): StreamWrite =
        gate.held({ WRITE_BUSY }) {
            when (val now = verdict.load()) {
                is Verdict.Failed -> return@held now.why
                is Verdict.Writing -> Unit
            }
            finished(writePolicy)
        }

    /** As the sender: asks for our FIN, if it was not asked for, and waits until quiche took it; inline, so it runs in its caller's one frame. */
    private suspend inline fun finished(policy: WritePolicy): StreamWrite {
        when (val asked = outbox.finishAsked()) {
            is Queued.All, is Queued.FinishedHere -> Unit
            is OutboxState.Over -> return notWritten(asked.why, 0)
        }
        return when (val taken = outbox.awaitFinTaken(policy)) {
            is StreamRoom.Room -> StreamWrite.Written
            is StreamRoom.DeadlinePassed -> cut(0)
            is StreamRoom.Over ->
                when (val why = taken.why) {
                    is StreamSend.NotSent.Finished -> StreamWrite.Written
                    is StreamSend.NotSent.PeerStopped, is StreamSend.NotSent.ConnectionEnded -> notWritten(why, 0)
                }
        }
    }

    override fun reset(code: QuicAppErrorCode) {
        outbox.resetHere()
        half.reset(code)
    }

    /** The block that owned this stream returned: a direction still open is finished. */
    suspend fun complete() {
        if (plainState() == PlainState.Open) finish()
    }

    /** The direction's state now, read for a failure's report only. */
    internal fun report(): String =
        "stream $id send: verdict ${when (val now = verdict.load()) {
            is Verdict.Writing -> "writing"
            is Verdict.Failed -> "failed ${now.why}"
        }}; ${outbox.report()}"

    /** Whether this direction is still open: not finished, reset or failed. */
    fun plainState(): PlainState = if (verdict.load() is Verdict.Writing && outbox.isOpen()) PlainState.Open else PlainState.Done

    /** Its block ended with this direction open: it is reset with [QuicAbortCodes.writeCut]. */
    fun cut() {
        if (plainState() == PlainState.Open) reset(codes.writeCut)
    }

    /** The deadline passed with [taken] bytes queued: the direction is reset, so the peer reads no part as the whole. */
    private fun cut(taken: Int): StreamWrite.NotWritten {
        val why = StreamWrite.NotWritten.DeadlinePassed(taken.toLong())
        if (!verdict.compareAndSet(Verdict.Writing, Verdict.Failed(why))) return stays()
        reset(codes.writeCut)
        return why
    }

    private fun over(
        why: StreamSend.NotSent.Over,
        start: Int,
        buffer: ReadBuffer,
    ): StreamWrite =
        when (why) {
            is StreamSend.NotSent.Finished -> StreamWrite.NotWritten.Finished
            is StreamSend.NotSent.PeerStopped, is StreamSend.NotSent.ConnectionEnded -> failed(why, start, buffer)
        }

    private fun failed(
        why: StreamSend.NotSent.Over,
        start: Int,
        buffer: ReadBuffer,
    ): StreamWrite.NotWritten = notWritten(why, buffer.position() - start)

    /** The first failure ends the direction and stays. */
    private fun notWritten(
        why: StreamSend.NotSent.Over,
        taken: Int,
    ): StreamWrite.NotWritten {
        val failure =
            when (why) {
                is StreamSend.NotSent.PeerStopped -> StreamWrite.NotWritten.PeerStopped(why.code)
                is StreamSend.NotSent.ConnectionEnded -> StreamWrite.NotWritten.ConnectionEnded(why.end)
                is StreamSend.NotSent.Finished -> return StreamWrite.NotWritten.Finished
            }
        return if (verdict.compareAndSet(Verdict.Writing, Verdict.Failed(failure))) failure else stays()
    }

    /** The failure that ended the direction first. */
    private fun stays(): StreamWrite.NotWritten =
        when (val first = verdict.load()) {
            is Verdict.Failed -> first.why
            is Verdict.Writing -> raise(Raised.StreamClosed(id, QuicStreamSide.Write), QuicCloseCircumstance.Ended)
        }
}
