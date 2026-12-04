@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.http3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.http3.codec.Http3ErrorCode
import com.ditchoom.socket.http3.codec.WebTransportErrorCode
import com.ditchoom.socket.http3.codec.WebTransportWire
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicStreamClosedException
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamWrite
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

// A WebTransport session's data streams (draft-ietf-webtrans-http3-17 §4.2-§4.4) over the core's own directions, read
// and written with no copy: the wrappers translate codes between the application's 32-bit space and HTTP/3's, and
// answer a session's end where the core would answer a stopped or reset stream.

/** A stream the peer opened in a session: both directions, or the receiving one alone. */
internal sealed interface WebTransportIncomingStream {
    val id: QuicStreamId
}

/**
 * One stream of a session as the session tracks it while either direction is open: [abandon] is how the session's end
 * reaches it, and each direction says when it is left. Once both are, the session forgets it.
 */
internal class LiveStream(
    val session: WebTransportSessionCore,
    private val raw: RawStream,
) {
    private val open =
        AtomicInt(
            when (raw) {
                is RawStream.Both -> SEND or RECEIVE
                is RawStream.ReceiveOnly -> RECEIVE
                is RawStream.SendOnly -> SEND
            },
        )

    /** [side] ([SEND], [RECEIVE] or both) is over; the last side to leave takes the stream out of its session. */
    fun left(side: Int) {
        while (true) {
            val now = open.load()
            if (now and side == 0) return
            val next = now and side.inv()
            if (open.compareAndSet(now, next)) {
                if (next == 0) session.streams.forget(this)
                return
            }
        }
    }

    /** Resets the sending direction and stops the receiving one with the HTTP/3 [code]. */
    fun abandon(code: Long) {
        val quic = QuicAppErrorCode(code)
        when (raw) {
            is RawStream.Both -> {
                raw.send.reset(quic)
                raw.receive.stop(quic)
            }
            is RawStream.ReceiveOnly -> raw.receive.stop(quic)
            is RawStream.SendOnly -> raw.send.reset(quic)
        }
    }

    companion object {
        const val SEND = 1
        const val RECEIVE = 2
    }
}

/** The session's end when it has one, else [otherwise]. */
internal inline fun WebTransportSessionCore.endOr(otherwise: () -> WebTransportSessionEnd): WebTransportSessionEnd =
    when (val now = state()) {
        is SessionState.Ended -> now.end
        SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> otherwise()
    }

/** An application code mapped into WebTransport's slice of HTTP/3's code space (draft-17 §4.4). */
internal fun WebTransportErrorCode.toQuic(): QuicAppErrorCode = QuicAppErrorCode(WebTransportWire.toHttp3ErrorCode(value.toLong()))

/** The sending direction of a session's stream. A write after the session ended answers its end. */
internal class WebTransportSendStream(
    private val send: QuicSendStream,
    private val live: LiveStream,
) {
    val id: QuicStreamId get() = send.id

    /** How long a write waits for the peer's flow control when the call names no other policy. */
    val writePolicy: WritePolicy get() = send.writePolicy

    /** Writes every remaining byte of [buffer]; QUIC copies them, so [buffer] stays the caller's. */
    suspend fun write(
        buffer: ReadBuffer,
        policy: WritePolicy = writePolicy,
    ): WebTransportWrite = answer(LEAVES_OPEN) { send.write(buffer, policy = policy) }

    /** [write] with the stream's FIN on the last bytes. */
    suspend fun writeAndFinish(
        buffer: ReadBuffer,
        policy: WritePolicy = writePolicy,
    ): WebTransportWrite = answer(LiveStream.SEND) { send.write(buffer, SendEnd.Finish, policy) }

    /** Ends this direction: the peer reads everything written, then the end. */
    suspend fun finish(): WebTransportWrite = answer(LiveStream.SEND) { send.finish() }

    /** Abandons this direction with the application's [code] (RESET_STREAM). */
    fun reset(code: WebTransportErrorCode) {
        send.reset(code.toQuic())
        live.left(LiveStream.SEND)
    }

    // A write the core refused ends the direction, save one refused for another call's write; once the session has ended,
    // its end is the answer.
    private suspend inline fun answer(
        leavesOnSuccess: Int,
        write: () -> StreamWrite,
    ): WebTransportWrite {
        // The session's end reset the direction: the end is the answer, whether or not the core would still take bytes.
        when (val now = live.session.state()) {
            is SessionState.Ended -> return WebTransportWrite.SessionEnded(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> Unit
        }
        val written =
            try {
                write()
            } catch (closed: QuicStreamClosedException) {
                return WebTransportWrite.SessionEnded(live.session.endOr { throw closed })
            }
        return when (written) {
            StreamWrite.Written -> {
                live.left(leavesOnSuccess)
                WebTransportWrite.Written
            }
            is StreamWrite.NotWritten -> {
                // A refusal for another call's write took nothing and ended nothing.
                if (written !== StreamWrite.NotWritten.SenderBusy) live.left(LiveStream.SEND)
                refused(written)
            }
        }
    }

    private fun refused(written: StreamWrite.NotWritten): WebTransportWrite.NotWritten =
        when (val now = live.session.state()) {
            is SessionState.Ended -> WebTransportWrite.SessionEnded(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining ->
                when (written) {
                    StreamWrite.NotWritten.Finished -> WebTransportWrite.Finished
                    StreamWrite.NotWritten.SenderBusy -> WebTransportWrite.SenderBusy
                    is StreamWrite.NotWritten.TooLarge -> WebTransportWrite.TooLarge(written.neededBytes, written.maxBytes)
                    is StreamWrite.NotWritten.PeerStopped ->
                        WebTransportWrite.PeerStopped(WebTransportWire.decodeStreamCode(written.code.value))
                    is StreamWrite.NotWritten.ConnectionEnded ->
                        WebTransportWrite.SessionEnded(WebTransportSessionEnd.ConnectionEnded(written.end))
                    is StreamWrite.NotWritten.DeadlinePassed -> WebTransportWrite.DeadlinePassed(written.bytesTaken)
                }
        }

    private companion object {
        const val LEAVES_OPEN = 0
    }
}

/** The receiving direction of a session's stream. A read after the session ended answers its end. */
internal class WebTransportReceiveStream(
    private val receive: QuicReceiveStream,
    private val live: LiveStream,
) : WebTransportIncomingStream {
    override val id: QuicStreamId get() = receive.id

    /** How long a read waits for bytes when the call names no other policy. */
    val readPolicy: ReadPolicy get() = receive.readPolicy

    /**
     * What [read] is inlined over: the [ReadBuffer] the next bytes are in, which [read] hands to [readDone], or the
     * [WebTransportRead.NoData] that says why none came, answered as a plain reference so no read allocates for it.
     */
    suspend fun readNext(policy: ReadPolicy): Any {
        when (val now = live.session.state()) {
            is SessionState.Ended -> return WebTransportRead.End.SessionEnded(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> Unit
        }
        val got =
            try {
                receive.readNext(policy)
            } catch (closed: QuicStreamClosedException) {
                return WebTransportRead.End.SessionEnded(live.session.endOr { throw closed })
            }
        return if (got is ReadBuffer) got else noData(got as ScopedRead.NoData)
    }

    /** What [read] is inlined over: its block is done with [bytes]. */
    fun readDone(bytes: ReadBuffer) = receive.readDone(bytes)

    /** Reads no more and asks the peer to stop sending, with the application's [code] (STOP_SENDING). */
    fun stop(code: WebTransportErrorCode) {
        receive.stop(code.toQuic())
        live.left(LiveStream.RECEIVE)
    }

    private fun noData(why: ScopedRead.NoData): WebTransportRead.NoData =
        when (why) {
            ScopedRead.DeadlinePassed -> WebTransportRead.DeadlinePassed
            is ScopedRead.End -> {
                live.left(LiveStream.RECEIVE)
                when (why) {
                    ScopedRead.End.PeerFinished -> WebTransportRead.End.PeerFinished
                    is ScopedRead.End.PeerReset -> WebTransportRead.End.PeerReset(WebTransportWire.decodeStreamCode(why.code.value))
                    is ScopedRead.End.ConnectionEnded ->
                        WebTransportRead.End.SessionEnded(live.session.endOr { WebTransportSessionEnd.ConnectionEnded(why.end) })
                }
            }
            // A plain read never answers Broken (only a typed frame read does); were it to, the stream gives no more, as
            // after a reset with the code HTTP/3 gives a broken frame.
            is ScopedRead.Broken -> {
                live.left(LiveStream.RECEIVE)
                WebTransportRead.End.PeerReset(WebTransportWire.decodeStreamCode(Http3ErrorCode.FRAME_ERROR))
            }
        }
}

/**
 * Waits for the stream's next bytes and runs [block] on them, as the core's `read`: the buffer is the stream's own, valid
 * only while [block] runs, and bytes it leaves unread are dropped.
 */
internal suspend inline fun <R> WebTransportReceiveStream.read(
    policy: ReadPolicy = readPolicy,
    block: (ReadBuffer) -> R,
): WebTransportRead<R> {
    val got = readNext(policy)
    if (got !is ReadBuffer) return WebTransportRead.noData(got as WebTransportRead.NoData)
    return try {
        WebTransportRead.data(block(got))
    } finally {
        readDone(got)
    }
}

/** A bidirectional stream of a session: its two directions, each used on its own. */
internal class WebTransportStream(
    val send: WebTransportSendStream,
    val receive: WebTransportReceiveStream,
) : WebTransportIncomingStream {
    override val id: QuicStreamId get() = receive.id

    operator fun component1(): WebTransportSendStream = send

    operator fun component2(): WebTransportReceiveStream = receive
}
