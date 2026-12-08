@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.outcome.Busy
import com.ditchoom.socket.quic.NotNow
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicSendSeam
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamRoom
import com.ditchoom.socket.quic.StreamRoomWait
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.core.stream.WriteEnd
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A [CoreSendStream]'s [QuicSendSeam], until HTTP/3's own streams speak the verbs. */
internal class CoreSendSeam(
    private val stream: CoreSendStream,
) : QuicSendSeam {
    override val id: QuicStreamId get() = stream.id
    override val writePolicy: WritePolicy get() = stream.writePolicy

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
        policy: WritePolicy,
    ): StreamWrite =
        stream.gate.held({ WRITE_BUSY }) {
            stream.placed(value, encoder, end, policy)
        }

    /**
     * Takes the sender and queues [bytes] from their position, read in place: the cursor is the count of bytes the
     * outbox took, so [bytes] never move. A write without our FIN that the queue takes whole at once gives the sender
     * back here and never makes the waiting loop's frame. Otherwise the sender passes, held, to [queuedReleasing].
     */
    override suspend fun write(
        bytes: ReadBuffer,
        end: SendEnd,
        policy: WritePolicy,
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
        return queuedReleasing(bytes, first, start, end, policy)
    }

    /** [queued], then our FIN taken when [end] asks for it, as the sender, which it gives back on its way out. */
    private suspend fun queuedReleasing(
        bytes: ReadBuffer,
        first: Int,
        start: Long,
        end: SendEnd,
        policy: WritePolicy,
    ): StreamWrite =
        try {
            when (val written = stream.queued(bytes, first, start, end.writeEnd(), policy)) {
                is StreamWrite.Written ->
                    when (end) {
                        SendEnd.More -> written
                        SendEnd.Finish -> stream.finished(policy)
                    }
                is StreamWrite.NotWritten -> written
            }
        } finally {
            stream.gate.release()
        }

    override suspend fun writeEnd(): StreamWrite =
        stream.gate.held({ WRITE_BUSY }) {
            val asked = stream.endAsked()
            if (asked === StreamWrite.Written) stream.finTaken(stream.outbox.awaitFinTaken(stream.writePolicy)) else asked
        }

    override fun reset(code: QuicAppErrorCode) = stream.reset(code)
}
