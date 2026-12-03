@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.quic.QuicAbortCodes
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.QuicStreamSide
import com.ditchoom.socket.quic.StreamRoom
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.quic.core.stream.WriteEnd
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
 * A [SendHalf] as the public [QuicSendStream]: one mechanism, the stream's [StreamOutbox]. [trySend] and [tryFinish]
 * queue without suspending; [write], [writeAndFinish] and [finish] are them in a loop with the outbox's waits, holding
 * the outbox's one sender from call to return. Every outcome of a write is a value, and a failure stays.
 */
@Published
internal class CoreSendStream(
    connection: CoreConnection,
    private val half: SendHalf,
    private val codes: QuicAbortCodes,
) : QuicSendStream {
    /** The stream's send queue; its receive direction listens to it for room. */
    val outbox = StreamOutbox(connection, half.id)
    private val verdict = AtomicReference<Verdict>(Verdict.Writing)

    override val id: QuicStreamId get() = half.id
    override val writePolicy: WritePolicy get() = half.writePolicy

    override fun trySend(bytes: ReadBuffer): StreamSend = sending(SENDER_BUSY) { outbox.queue(bytes, WriteEnd.More).answer(outbox.full) }

    override fun tryFinish(): StreamSend = sending(SENDER_BUSY) { outbox.finishAsked().answer(outbox.full) }

    /** [trySend] of [lastBytes] that asks for our FIN in the same step, so the loop hands quiche both at once. */
    override fun tryFinish(lastBytes: ReadBuffer): StreamSend =
        sending(SENDER_BUSY) { outbox.queue(lastBytes, WriteEnd.Finish).answer(outbox.full) }

    override suspend fun write(
        buffer: ReadBuffer,
        policy: WritePolicy,
    ): StreamWrite = sending(WRITE_BUSY) { queued(buffer, policy, WriteEnd.More) }

    /** [block] as the stream's one sender, given back on every way out; with another call sending it answers [busy]. */
    private inline fun <R> sending(
        busy: R,
        block: () -> R,
    ): R {
        if (outbox.claim() == SenderClaim.Busy) return busy
        try {
            return block()
        } finally {
            outbox.release()
        }
    }

    /**
     * As the sender: queues all of [buffer], waiting for room as it must; with [WriteEnd.Finish] our FIN goes in the step
     * that queues its last bytes. Inline, as is [finished]: the call that holds the sender is the one suspending frame.
     */
    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun queued(
        buffer: ReadBuffer,
        policy: WritePolicy,
        end: WriteEnd,
    ): StreamWrite {
        when (val now = verdict.load()) {
            is Verdict.Failed -> return now.why
            is Verdict.Writing -> Unit
        }
        val start = buffer.position()
        while (true) {
            when (val sent = outbox.queue(buffer, end)) {
                is Queued.All -> return StreamWrite.Written
                is Queued.Ended -> return over(sent.why(), start, buffer)
                is Queued.Part ->
                    when (val room = outbox.awaitRoomHeld(policy)) {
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
        sending(WRITE_BUSY) {
            val written = queued(buffer, policy, WriteEnd.Finish)
            if (written !is StreamWrite.Written) return@sending written
            finished(policy)
        }

    override suspend fun finish(): StreamWrite =
        sending(WRITE_BUSY) {
            when (val now = verdict.load()) {
                is Verdict.Failed -> return@sending now.why
                is Verdict.Writing -> Unit
            }
            finished(writePolicy)
        }

    /** As the sender: asks for our FIN, if it was not asked for, and waits until quiche took it. */
    @Suppress("NOTHING_TO_INLINE")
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
