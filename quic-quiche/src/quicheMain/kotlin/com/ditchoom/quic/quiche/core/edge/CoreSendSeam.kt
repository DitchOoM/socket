@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.Busy
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicSendSeam
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamRoom
import com.ditchoom.quic.StreamRoomWait
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A [CoreSendStream]'s [QuicSendSeam], until HTTP/3's own streams speak the verbs. */
internal class CoreSendSeam(
    private val stream: CoreSendStream,
) : QuicSendSeam {
    override val id: QuicStreamId get() = stream.id
    override val writePolicy: Deadline get() = stream.writePolicy

    override fun turnDue(): Boolean = stream.turnDue()

    override suspend fun giveTurn() = stream.giveTurn()

    /** The answer for want of room; its wait takes the sender as a call of its own, or answers room at once. */
    private fun full() =
        NotNow.WindowFull(
            StreamRoomWait { policy ->
                stream.gate.held({ StreamRoom.Room }) { stream.outbox.awaitRoom(policy) }
            },
        )

    override fun tryWriteEnd(): StreamSend = stream.gate.held({ SENDER_BUSY }) { stream.outbox.finishAsked().answer { full() } }

    override fun <T> tryWriteValue(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
    ): StreamSend = stream.gate.held({ SENDER_BUSY }) { stream.outbox.place(value, encoder, end.writeEnd()).answer { full() } }

    override suspend fun <T> writeValue(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
        policy: Deadline,
    ): StreamWrite =
        stream.gate.held({ WRITE_BUSY }) {
            stream.placed(value, encoder, end, CallEnd.of(policy, stream.gate.clocks))
        }

    /**
     * Takes the sender and queues [bytes] from their position, read in place: the cursor is the count of bytes the
     * outbox took, so [bytes] never move. A write without our FIN that the queue takes whole at once gives the sender
     * back here and never makes the waiting loop's frame. Otherwise the sender passes, held, to [queuedReleasing].
     */
    override suspend fun write(
        bytes: ReadBuffer,
        end: SendEnd,
        policy: Deadline,
    ): StreamWrite {
        if (stream.gate.claim() == SenderClaim.Busy) return WRITE_BUSY
        when (val now = stream.verdict()) {
            is Verdict.Failed -> {
                stream.gate.release()
                return now.why
            }
            is Verdict.Writing, is Verdict.Reset -> Unit
        }
        val first = bytes.position()
        val start = stream.outbox.queuedEver()
        when (end) {
            SendEnd.More ->
                if (stream.gate.firstTry({ it !== Queued.All }) { stream.outbox.queue(bytes, first, WriteEnd.More) } === Queued.All) {
                    return StreamWrite.Written
                }
            SendEnd.Finish -> Unit
        }
        return queuedReleasing(bytes, first, start, end, CallEnd.of(policy, stream.gate.clocks))
    }

    /** [queued], then our FIN taken when [end] asks for it, as the sender, which it gives back on its way out. */
    private suspend fun queuedReleasing(
        bytes: ReadBuffer,
        first: Int,
        start: Long,
        end: SendEnd,
        until: CallEnd,
    ): StreamWrite =
        try {
            when (val written = stream.queued(bytes, first, start, end.writeEnd(), until)) {
                is StreamWrite.Written ->
                    when (end) {
                        SendEnd.More -> written
                        SendEnd.Finish -> stream.finished(until)
                    }
                is StreamWrite.NotWritten -> written
            }
        } finally {
            stream.gate.release()
        }

    override suspend fun writeEnd(policy: Deadline): StreamWrite =
        stream.gate.held({ WRITE_BUSY }) {
            val asked = stream.endAsked()
            if (asked === StreamWrite.Written) stream.finTaken(stream.outbox.awaitFinTaken(policy)) else asked
        }

    override fun reset(code: QuicAppErrorCode) = stream.reset(code)

    override fun resetUnfinished(code: QuicAppErrorCode) = stream.resetAfterAcked(code)

    override fun whenNothingWent(then: () -> Unit) = stream.whenNothingWent(then)
}
