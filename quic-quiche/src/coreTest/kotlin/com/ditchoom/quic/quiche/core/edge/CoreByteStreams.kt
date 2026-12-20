package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.ByteStreamOrigin
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.Deadline
import com.ditchoom.io.ReplaySafe
import com.ditchoom.io.Arrival as IoArrival
import com.ditchoom.outcome.End
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.quiche.ByteStreamOrigin
import com.ditchoom.io.Resettable
import com.ditchoom.io.WriteResult
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamSide
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.HandshakeRecord
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.OwnedStream
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.core.conn.Arrival
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlin.time.Duration

/*
 * A white-box test reads and writes a core connection's streams through the core's own halves. These calls wrap those
 * halves as a [OwnedStream] so a test can drive a stream with the byte-stream verbs; production hands out the core's
 * 5.0 stream shapes only.
 */

/** Opens the next bidirectional stream, as both of its halves behind a [QuicByteStream]. */
internal suspend fun CoreConnection.openStream(wait: Duration = Duration.INFINITE): QuicByteStream = byteStream(halves.openBidirectional(wait))

/** Opens the next unidirectional stream, as its send half behind a [QuicByteStream]. */
internal suspend fun CoreConnection.openUniStream(): QuicByteStream = byteStream(halves.openSendOnly())

/** Accepts the next stream the peer opened, of either kind. */
internal suspend fun CoreConnection.acceptStream(): QuicByteStream = byteStream(halves.accept())

/** Every stream the peer opens, as a [QuicByteStream] each. */
internal fun CoreConnection.streams(): Flow<QuicByteStream> = edge.incoming.all().map { byteStream(halves.incomingOf(it)) }

/** The ALPN the handshake settled on, which an established connection has. */
internal val CoreConnection.applicationProtocol: ApplicationProtocol
    get() =
        when (val settled = edge.handshake.value) {
            is HandshakeRecord.Settled -> settled.applicationProtocol
            HandshakeRecord.Pending -> error("the handshake has not completed")
        }

/**
 * Every bidirectional stream the peer opens, each accepted as replay-safe the moment it arrives (an early one is not held for
 * the handshake), with how it arrived.
 */
internal suspend fun QuicConnection.acceptReplaySafe(each: suspend (QuicStream, ByteStreamOrigin) -> Unit): End =
    acceptEach { arrival ->
        when (arrival) {
            is IoArrival.Confirmed -> each(arrival.stream, ByteStreamOrigin.Confirmed)
            is IoArrival.Early -> each(arrival.acceptReplay(ReplaySafe.Idempotent), ByteStreamOrigin.Early { arrival.confirmed() })
        }
    }

/** [handleStreams] handing each stream to [handler] as a [QuicByteStream]. */
internal suspend fun CoreConnection.handleStreams(
    resetCode: HandlerResetCode = HandlerResetCode.Default,
    handler: suspend (QuicByteStream) -> Unit,
): StreamsHandled = handleStreams(resetCode, Handled.Both, ::byteStream, handler)

internal fun CoreConnection.byteStream(stream: BidiStream): QuicByteStream =
    QuicByteStream(stream.id, CoreStream(stream), ByteStreamOrigin.Confirmed)

internal fun CoreConnection.byteStream(send: SendHalf): QuicByteStream =
    QuicByteStream(send.id, CoreSendOnlyStream(send, readPolicy), ByteStreamOrigin.Confirmed)

/** A stream that arrived in 0-RTT is read only once the handshake completes, unless it is marked replay-safe. */
internal fun CoreConnection.byteStream(incoming: IncomingStream): QuicByteStream =
    when (incoming) {
        is IncomingStream.Bidirectional -> QuicByteStream(incoming.stream.id, CoreStream(incoming.stream), originOf(incoming.arrival))
        is IncomingStream.ReceiveOnly ->
            QuicByteStream(incoming.receive.id, ReceiveOnlyByteStream(incoming.receive, writePolicy), originOf(incoming.arrival))
    }

private fun CoreConnection.originOf(arrival: Arrival): ByteStreamOrigin =
    when (arrival) {
        Arrival.Confirmed -> ByteStreamOrigin.Confirmed
        Arrival.Early -> ByteStreamOrigin.Early(::established)
    }

/** A bidirectional stream of a [CoreConnection] as the public [OwnedStream] contract sees it: both of its halves. */
internal class CoreStream(
    private val stream: BidiStream,
) : OwnedStream,
    OwnedHalfCloseable,
    Resettable {
    override val readPolicy: Deadline get() = stream.receive.readPolicy
    override val writePolicy: Deadline get() = stream.send.writePolicy

    /** Open until the caller closes or resets it; our FIN alone leaves it open for reads. */
    override val isOpen: Boolean get() = stream.receive.isOpen()

    // The half's answer is taken in this frame: a layer that only forwarded an Outcome would cost a frame and a box of its own.
    override suspend fun read(deadline: Duration): Outcome<ReadBuffer> = resultOf(stream.receive.take(deadline), currentCoroutineContext())

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult = stream.send.write(buffer, deadline)

    override suspend fun finishWriting() = stream.send.finish()

    override suspend fun close() {
        try {
            stream.send.finish()
        } finally {
            stream.receive.close()
        }
    }

    /** Resets both directions with [errorCode]: STOP_SENDING for the peer's, RESET_STREAM for ours; once only. */
    override suspend fun reset(errorCode: Long) {
        val code = QuicAppErrorCode(errorCode)
        when (stream.receive.stop(code)) {
            Stopping.Now -> stream.send.reset(code)
            Stopping.Already -> Unit
        }
    }
}

/**
 * A send-only stream as the public [OwnedStream] contract sees it, which has a read: a read is refused as a direction the
 * stream does not have. The core's own [SendHalf] has no read.
 */
internal class CoreSendOnlyStream(
    private val send: SendHalf,
    override val readPolicy: Deadline,
) : OwnedStream,
    OwnedHalfCloseable,
    Resettable {
    override val writePolicy: Deadline get() = send.writePolicy
    override val isOpen: Boolean get() = send.isOpen()

    override suspend fun read(deadline: Duration): Outcome<ReadBuffer> = absent(send.id, QuicStreamSide.Read)

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult = send.write(buffer, deadline)

    override suspend fun finishWriting() = send.finish()

    override suspend fun close() = send.finish()

    override suspend fun reset(errorCode: Long) = send.reset(QuicAppErrorCode(errorCode))
}

/** A stream the peer opened to send only, whose write is refused as a direction it does not have. */
private class ReceiveOnlyByteStream(
    private val receive: ReceiveHalf,
    override val writePolicy: Deadline,
) : OwnedStream,
    OwnedHalfCloseable,
    Resettable {
    override val readPolicy: Deadline get() = receive.readPolicy
    override val isOpen: Boolean get() = receive.isOpen()

    override suspend fun read(deadline: Duration): Outcome<ReadBuffer> = receive.read(deadline)

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult = absent(receive.id, QuicStreamSide.Write)

    override suspend fun finishWriting(): Unit = absent(receive.id, QuicStreamSide.Write)

    override suspend fun close() = receive.close()

    override suspend fun reset(errorCode: Long) {
        receive.stop(QuicAppErrorCode(errorCode))
    }
}

private fun absent(
    id: QuicStreamId,
    side: QuicStreamSide,
): Nothing = raise(Raised.NoSuchDirection(id, side), QuicCloseCircumstance.Ended)
