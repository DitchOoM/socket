package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.ReplaySafe
import com.ditchoom.io.Resettable
import com.ditchoom.io.WriteResult
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamAbort
import com.ditchoom.quic.QuicStreamException
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamSide
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.quiche.ByteStreamOrigin
import com.ditchoom.quic.quiche.HandshakeRecord
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.OwnedStream
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.core.conn.Arrival
import com.ditchoom.quic.read
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.time.Duration
import com.ditchoom.io.Arrival as IoArrival

/*
 * A white-box test reads and writes a core connection's streams through the core's own halves. These calls wrap those
 * halves as a [OwnedStream] so a test can drive a stream with the byte-stream verbs; production hands out the core's
 * 5.0 stream shapes only.
 */

/** Opens the next bidirectional stream, as both of its halves behind a [QuicByteStream]. */
internal suspend fun CoreConnection.openStream(wait: Duration = Duration.INFINITE): QuicByteStream =
    byteStream(halves.openBidirectional(wait))

/** Opens the next bidirectional stream, with the count of what its writes came to beside its [QuicByteStream]. */
internal suspend fun CoreConnection.openCounted(): CountedStream {
    val stream = CoreStream(halves.openBidirectional(Duration.INFINITE))
    return CountedStream(QuicByteStream(stream.id, stream, ByteStreamOrigin.Confirmed), stream.writes)
}

/** A stream a test writes through [bytes], and how far its bytes got as [writes] tells. */
internal class CountedStream(
    val bytes: QuicByteStream,
    val writes: OwnedWrites,
)

/** Opens the next unidirectional stream, as its send half behind a [QuicByteStream]. */
internal suspend fun CoreConnection.openUniStream(): QuicByteStream = byteStream(halves.openSendOnly())

/** Accepts the next stream the peer opened, of either kind. */
internal suspend fun CoreConnection.acceptStream(): QuicByteStream = byteStream(halves.accept())

/** [each] with every stream the peer opens, until the connection's end is thrown. No flow: a collector cancelled as it emits would lose a stream. */
internal suspend inline fun CoreConnection.eachStream(each: (QuicByteStream) -> Unit): Nothing {
    while (true) each(acceptStream())
}

/** [each] with every connection the server offers, until it stopped. */
internal suspend inline fun CoreServer.eachConnection(each: (CoreConnection) -> Unit) {
    while (true) {
        when (val next = next()) {
            is ServerNext.Offered -> each(next.connection)
            ServerNext.Stopped -> return
            ServerNext.Late -> error("a wait without a limit came to one")
        }
    }
}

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
    when (this) {
        is EarlyQuicConnection ->
            acceptEachEarly { arrival ->
                when (arrival) {
                    is IoArrival.Confirmed -> each(arrival.stream, ByteStreamOrigin.Confirmed)
                    is IoArrival.Early -> each(arrival.acceptReplay(ReplaySafe.Idempotent), ByteStreamOrigin.Early { arrival.confirmed() })
                }
            }
        else -> acceptEach { stream -> each(stream, ByteStreamOrigin.Confirmed) }
    }

/** Ends this connection as an application does: [QuicConnection.close] within [how]'s limit, or [QuicConnection.abort]. */
internal suspend fun QuicConnection.endedAs(how: Shutdown): ShutdownReport =
    when (how) {
        is Shutdown.Graceful -> close(within = how.within)
        Shutdown.Immediate -> closeAs(how, CloseAsker.App, UnfinishedWhy.Immediate)
    }

/** [acceptEachStream] handing each stream to [handler] as a [QuicByteStream]; a failed handler's halves are abandoned with code 0x2. */
internal suspend fun CoreConnection.acceptEachStream(handler: suspend (QuicByteStream) -> Unit): StreamsHandled =
    acceptEachStream(
        Handled.Both,
        shape = { it to byteStream(it) },
        fail = { (incoming, _) -> failed(incoming, QuicAppErrorCode(0x2L)) },
    ) { (_, stream) -> handler(stream) }

private fun failed(
    stream: IncomingStream,
    code: QuicAppErrorCode,
) {
    when (stream) {
        is IncomingStream.Bidirectional -> {
            stream.stream.receive.stop(code)
            stream.stream.send.reset(code, AbortWhy.AppAsked)
        }
        is IncomingStream.ReceiveOnly -> stream.receive.stop(code)
    }
}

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

/**
 * A receiving half read through the reader every app's stream has ([CoreReceiveStream]), each chunk copied into a buffer
 * the caller owns. One for each half: the reader keeps what a read left.
 */
internal class OwnedReads(
    private val half: ReceiveHalf,
) {
    private val stream = CoreReceiveStream(half.connection, half, Arrival.Confirmed, half.connection.codes, NoRoomSource)

    /** The next chunk, or the peer's end of the stream; the connection's end and a passed [deadline] raise. */
    suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> =
        stream.seam
            .read(if (deadline.isFinite()) Deadline.Within(deadline) else Deadline.UntilClosed) { copyOf(it) }
            .fold(
                { Outcome.ok(it) },
                { why ->
                    when (why) {
                        is ScopedRead.End.PeerFinished -> Outcome.failed(End.PeerFinished)
                        is ScopedRead.End.PeerReset -> Outcome.failed(End.PeerReset(why.code))
                        is ScopedRead.End.ConnectionEnded -> half.connection.raiseEnd()
                        is ScopedRead.DeadlinePassed -> raiseFailure(OpFailure.DeadlinePassed(deadline), QuicCloseCircumstance.Ended)
                        is ScopedRead.Broken, is ScopedRead.EndedShort -> error("the read asked for any bytes and no frame: $why")
                    }
                },
            )

    /** Reads no more, without telling the peer. */
    fun close() {
        half.close()
        stream.complete()
    }

    fun stop(code: QuicAppErrorCode): Stopping = if (half.isOpen()) Stopping.Now.also { stream.stop(code) } else Stopping.Already

    private fun copyOf(bytes: ReadBuffer): ReadBuffer {
        val copy = half.connection.bufferFactory.allocate(bytes.remaining().bytes)
        copy.write(bytes)
        copy.resetForRead()
        return copy
    }
}

/**
 * A sending half written through the sender every app's stream has ([CoreSendStream]); what a write came to is raised, as a
 * byte stream's is. One for each half: the sender keeps the queue.
 */
internal class OwnedWrites(
    private val half: SendHalf,
) {
    private val stream = CoreSendStream(half.connection, half, half.connection.codes)

    val id: QuicStreamId get() = half.id

    /** The bytes the stream's queue took since it opened, those of a write that was then refused included: all that goes to the peer. */
    fun queued(): Long = stream.outbox.queuedEver()

    /** The bytes quiche took of them. */
    fun handedOver(): Long = stream.outbox.headAt()

    val writePolicy: Deadline get() = half.writePolicy

    /** Whether this half still takes bytes: neither finished nor reset. */
    fun isOpen(): Boolean = stream.plainState() == PlainState.Open

    /** Writes all of [buffer], waiting at most [deadline] for room. */
    suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult {
        val length = buffer.remaining()
        if (length == 0) return WriteResult.NothingToWrite
        val policy = if (deadline.isFinite()) Deadline.Within(deadline) else Deadline.UntilClosed
        when (val why = stream.seam.write(buffer, SendEnd.More, policy)) {
            is StreamWrite.Written -> buffer.position(buffer.limit())
            is StreamWrite.NotWritten -> raised(why, deadline)
        }
        return WriteResult.Wrote.of(length, 0)
    }

    /** Ends this half with our FIN and waits until quiche took it. A half already finished or reset is left as it is. */
    suspend fun finish() {
        if (!isOpen()) return
        when (val why = stream.seam.writeEnd()) {
            is StreamWrite.Written -> Unit
            is StreamWrite.NotWritten -> raised(why, Duration.INFINITE)
        }
    }

    fun reset(code: QuicAppErrorCode) = stream.reset(code)

    private fun raised(
        why: StreamWrite.NotWritten,
        deadline: Duration,
    ): Nothing =
        when (why) {
            is Gone.Finished -> raise(Raised.StreamClosed(id, QuicStreamSide.Write), QuicCloseCircumstance.Ended)
            is Gone.PeerStopped -> throw QuicStreamException(id, QuicStreamAbort.StopSending(why.code))
            is Gone.ConnectionEnded -> raiseEnded(why.end, QuicCloseCircumstance.Ended)
            is Gone.DeadlinePassed -> raiseFailure(OpFailure.DeadlinePassed(deadline), QuicCloseCircumstance.Ended)
            else -> error("a write of one caller's bytes answered $why")
        }
}

/** The connection's end, raised to a caller told of it. */
private fun CoreConnection.raiseEnd(): Nothing =
    when (val end = end()) {
        is EdgeEnd.Ended -> raise(Raised.ConnEnded(end.end), QuicCloseCircumstance.Ended)
        is EdgeEnd.Open -> error("a stream was told of an end the connection has not")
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

    private val reads = OwnedReads(stream.receive)
    val id: QuicStreamId get() = stream.id
    val writes = OwnedWrites(stream.send)

    override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> = reads.read(deadline)

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult = writes.write(buffer, deadline)

    override suspend fun finishWriting() = writes.finish()

    override suspend fun close() {
        try {
            writes.finish()
        } finally {
            reads.close()
        }
    }

    /** Resets both directions with [errorCode]: STOP_SENDING for the peer's, RESET_STREAM for ours; once only. */
    override suspend fun reset(errorCode: Long) {
        val code = QuicAppErrorCode(errorCode)
        when (reads.stop(code)) {
            Stopping.Now -> writes.reset(code)
            Stopping.Already -> Unit
        }
    }
}

/**
 * A send-only stream as the public [OwnedStream] contract sees it, which has a read: a read is refused as a direction the
 * stream does not have. The core's own [SendHalf] has no read.
 */
internal class CoreSendOnlyStream(
    half: SendHalf,
    override val readPolicy: Deadline,
) : OwnedStream,
    OwnedHalfCloseable,
    Resettable {
    private val send = OwnedWrites(half)
    override val writePolicy: Deadline get() = send.writePolicy
    override val isOpen: Boolean get() = send.isOpen()

    override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> = absent(send.id, QuicStreamSide.Read)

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

    private val reads = OwnedReads(receive)

    override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> = reads.read(deadline)

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult = absent(receive.id, QuicStreamSide.Write)

    override suspend fun finishWriting(): Unit = absent(receive.id, QuicStreamSide.Write)

    override suspend fun close() = reads.close()

    override suspend fun reset(errorCode: Long) {
        reads.stop(QuicAppErrorCode(errorCode))
    }
}

private fun absent(
    id: QuicStreamId,
    side: QuicStreamSide,
): Nothing = raise(Raised.NoSuchDirection(id, side), QuicCloseCircumstance.Ended)
