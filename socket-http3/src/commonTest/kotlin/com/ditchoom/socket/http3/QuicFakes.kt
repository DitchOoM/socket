package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.flow.ByteStream
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.http3.codec.Http3ErrorCode
import com.ditchoom.socket.quic.DatagramReceive
import com.ditchoom.socket.quic.DatagramSend
import com.ditchoom.socket.quic.LentBuffer
import com.ditchoom.socket.quic.LentSend
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicCloseChoice
import com.ditchoom.socket.quic.QuicCloseOutcome
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicConnectionIdentity
import com.ditchoom.socket.quic.QuicConnectionLife
import com.ditchoom.socket.quic.QuicDatagramBatch
import com.ditchoom.socket.quic.QuicDatagrams
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicFrameFailure
import com.ditchoom.socket.quic.QuicFullHandshakeReason
import com.ditchoom.socket.quic.QuicHandshakeFacts
import com.ditchoom.socket.quic.QuicIncomingStream
import com.ditchoom.socket.quic.QuicPeerLeaf
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicResumptionOutcome
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicSessionId
import com.ditchoom.socket.quic.QuicStatsRead
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.QuicStreamClosedException
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.QuicStreamOrigin
import com.ditchoom.socket.quic.QuicStreamReceiver
import com.ditchoom.socket.quic.QuicStreamSide
import com.ditchoom.socket.quic.QuicWireConnectionId
import com.ditchoom.socket.quic.ReadAtLeast
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamOpen
import com.ditchoom.socket.quic.StreamReceive
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

// The 5.0 stream and connection fakes HTTP/3's unit tests drive the production seam (QuicLink, H3Stream) with. A
// stream fake is a 5.0 QuicReceiveStream / QuicSendStream / QuicStream over one of the buffer-flow doubles in
// PeerStreamDoubles and the suites: the double scripts the peer's bytes and records what the endpoint sent, and the
// fake translates between the two vocabularies, so the doubles stay as small as the behaviour each test is about.

/**
 * What the endpoint did to a double's stream, in the peer's terms: a fake calls these as the endpoint calls the 5.0
 * stream. A double that does not care keeps the defaults.
 */
internal interface PeerSees {
    /** STOP_SENDING with [code]: `H3_NO_ERROR` is how HTTP/3 closes a stream it is done reading. */
    fun stopped(code: Long) {}

    /** RESET_STREAM with [code] on the endpoint's sending direction. */
    fun reset(code: Long) {}

    /** The endpoint's FIN, alone (not carried by a write). */
    fun finished() {}

    /** [bytes]' remaining bytes were written, carrying the endpoint's FIN when [fin]; [PeerConnectionGone] refuses them. */
    fun written(
        bytes: ReadBuffer,
        fin: Boolean,
    ) {
        while (bytes.remaining() > 0) bytes.readByte()
    }
}

/**
 * The connection ending under a stream the peer never finished: a double's read throws it, and the 5.0 fake answers
 * [ScopedRead.End.ConnectionEnded] with [end], as the core does.
 */
internal class PeerConnectionGone(
    val end: QuicConnectionEnd = QuicConnectionEnd.ByPeerTransport(QuicError.NoError),
) : Exception("connection closed with the stream unfinished")

/**
 * The peer resetting the stream with [code]: a double's read throws it, and the 5.0 fake answers
 * [ScopedRead.End.PeerReset] carrying [code], as the core does. A double that answers [ReadResult.Reset] instead
 * scripts no code, so it reads as `H3_REQUEST_CANCELLED`.
 */
internal class PeerStreamReset(
    val code: Long,
) : Exception("stream reset by the peer with $code")

/**
 * The receiving direction of [double] as a 5.0 [QuicReceiveStream]. A read deadline the double raises as a timeout is
 * [ScopedRead.DeadlinePassed], a value, as the core answers it; a lent buffer is freed once the read is done with it.
 */
internal class FakeReceive(
    id: Long,
    private val double: ByteStream,
    override val origin: QuicStreamOrigin = QuicStreamOrigin.Confirmed,
    /** What a frame a receive refuses stops the stream with: the code HTTP/3 gives the connection. */
    private val brokenFrame: QuicAppErrorCode = QuicAppErrorCode(Http3ErrorCode.FRAME_ERROR),
) : QuicReceiveStream {
    override val id: QuicStreamId = QuicStreamId(id)
    override val readPolicy: ReadPolicy = ReadPolicy.Bounded(15.seconds)

    override fun markReplaySafe() {}

    /** Whether [stop] was called: the core then refuses every later read, as this fake does. */
    private var stopped = Stopped.No

    private enum class Stopped { No, Yes }

    /** What a keeping read's block left unread: the start of what the next read is shown. */
    private var kept: Kept = Kept.Nothing

    /** The end the double gave, which every read after answers once nothing is kept. */
    private var over: Over = Over.No

    private sealed interface Kept {
        data object Nothing : Kept

        class Bytes(
            val bytes: ReadBuffer,
        ) : Kept
    }

    private sealed interface Over {
        data object No : Over

        class With(
            val end: ScopedRead.End,
        ) : Over
    }

    override suspend fun readNext(policy: ReadPolicy): Any = readNextKeeping(policy, ReadAtLeast.Any)

    /** As the core answers: the kept bytes and what came after in one buffer, or the end while fewer are kept. */
    override suspend fun readNextKeeping(
        policy: ReadPolicy,
        atLeast: ReadAtLeast,
    ): Any = keptAtLeast(policy, atLeast.bytes)

    private suspend fun keptAtLeast(
        policy: ReadPolicy,
        need: Int,
    ): Any {
        when (stopped) {
            Stopped.No -> Unit
            Stopped.Yes -> throw QuicStreamClosedException(id.id, QuicStreamSide.Read)
        }
        while (true) {
            val have = kept
            if (have is Kept.Bytes && have.bytes.remaining() >= need) {
                kept = Kept.Nothing
                return have.bytes
            }
            when (val ended = over) {
                is Over.With -> return ended.end
                Over.No -> Unit
            }
            when (val more = fromDouble(policy)) {
                is ReadBuffer -> kept = Kept.Bytes(joined(have, more))
                is ScopedRead.End -> over = Over.With(more)
                else -> return more
            }
        }
    }

    private suspend fun fromDouble(policy: ReadPolicy): Any {
        val result =
            try {
                double.read(policy.toDeadline())
            } catch (e: TimeoutCancellationException) {
                // A parent's deadline cancels this reader with its own timeout: that stays a cancellation.
                currentCoroutineContext().ensureActive()
                return ScopedRead.DeadlinePassed
            } catch (gone: PeerConnectionGone) {
                return ScopedRead.End.ConnectionEnded(gone.end)
            } catch (reset: PeerStreamReset) {
                return ScopedRead.End.PeerReset(QuicAppErrorCode(reset.code))
            }
        return when (result) {
            is ReadResult.Data -> result.buffer
            ReadResult.End -> ScopedRead.End.PeerFinished
            ReadResult.Reset -> ScopedRead.End.PeerReset(QuicAppErrorCode(Http3ErrorCode.REQUEST_CANCELLED))
        }
    }

    private fun joined(
        have: Kept,
        more: ReadBuffer,
    ): ReadBuffer =
        when (have) {
            Kept.Nothing -> more
            is Kept.Bytes -> {
                val both = BufferFactory.Default.allocate(have.bytes.remaining() + more.remaining())
                both.write(have.bytes)
                both.write(more)
                both.resetForRead()
                have.bytes.freeIfNeeded()
                more.freeIfNeeded()
                both
            }
        }

    override fun readDone(bytes: ReadBuffer) {
        bytes.freeIfNeeded()
    }

    override fun readKept(bytes: ReadBuffer) {
        if (bytes.remaining() > 0) kept = Kept.Bytes(bytes) else bytes.freeIfNeeded()
    }

    /** The bytes a receive's frame is in, held until [receiveDone]. */
    private var framed: Kept = Kept.Nothing

    /** As the core answers: a frame whole in the kept bytes, decoded in place, or why there is none. */
    override suspend fun receiveNext(
        decoder: Decoder<*>,
        framing: FrameDetector,
        maxFrameBytes: Int,
        policy: ReadPolicy,
    ): Any {
        var need = 1
        while (true) {
            val got = keptAtLeast(policy, need)
            if (got !is ReadBuffer) {
                val held =
                    when (val have = kept) {
                        Kept.Nothing -> 0
                        is Kept.Bytes -> have.bytes.remaining()
                    }
                return if (got == ScopedRead.End.PeerFinished &&
                    held > 0
                ) {
                    ScopedRead.Broken(QuicFrameFailure.Truncated(held.toLong()))
                } else {
                    got
                }
            }
            when (val frame = frameAt(got, decoder, framing, maxFrameBytes)) {
                is HeldFrame.Partial -> {
                    kept = Kept.Bytes(got)
                    need = frame.need
                }
                is HeldFrame.Refused -> {
                    kept = Kept.Bytes(got)
                    stop(brokenFrame)
                    return ScopedRead.Broken(frame.failure)
                }
                is HeldFrame.Whole -> {
                    framed = Kept.Bytes(got)
                    return frame.value
                }
            }
        }
    }

    override fun receiveDone() {
        when (val now = framed) {
            Kept.Nothing -> Unit
            is Kept.Bytes -> readKept(now.bytes)
        }
        framed = Kept.Nothing
    }

    override fun stop(code: QuicAppErrorCode) {
        stopped = Stopped.Yes
        dropKept()
        (double as? PeerSees)?.stopped(code.value)
    }

    /** As the core does at a stop, or once the handler that owned the stream returned: kept bytes are dropped. */
    fun dropKept() {
        when (val have = kept) {
            Kept.Nothing -> Unit
            is Kept.Bytes -> have.bytes.freeIfNeeded()
        }
        kept = Kept.Nothing
    }

    override fun receive(receiver: QuicStreamReceiver): StreamReceive = throw UnsupportedOperationException("HTTP/3 reads")
}

/** The sending direction of [double] as a 5.0 [QuicSendStream]: every write is taken whole. */
internal class FakeSend(
    id: Long,
    private val double: ByteStream,
) : QuicSendStream {
    override val id: QuicStreamId = QuicStreamId(id)
    override val writePolicy: WritePolicy = WritePolicy.Bounded(15.seconds)

    /** What the next write answers instead of taking the bytes, when a test makes the peer refuse them. */
    var refuseWith: StreamWrite.NotWritten? = null
    var finishRefusal: StreamWrite.NotWritten? = null
    var finishes = 0

    override suspend fun write(
        bytes: ReadBuffer,
        end: SendEnd,
        policy: WritePolicy,
    ): StreamWrite {
        // The real stream reads the caller's bytes in place; the fake reads them through and puts the position back.
        val at = bytes.position()
        return try {
            take(bytes, fin = end == SendEnd.Finish)
        } finally {
            bytes.position(at)
        }
    }

    private fun take(
        buffer: ReadBuffer,
        fin: Boolean,
    ): StreamWrite {
        refuseWith?.let { return it }
        try {
            when (val sees = double as? PeerSees) {
                null -> while (buffer.remaining() > 0) buffer.readByte()
                else -> sees.written(buffer, fin)
            }
        } catch (gone: PeerConnectionGone) {
            return StreamWrite.NotWritten.ConnectionEnded(gone.end)
        }
        return StreamWrite.Written
    }

    override suspend fun finish(): StreamWrite {
        finishes++
        finishRefusal?.let { return it }
        (double as? PeerSees)?.finished()
        return StreamWrite.Written
    }

    override fun reset(code: QuicAppErrorCode) {
        (double as? PeerSees)?.reset(code.value)
    }

    /** What the next try-send answers instead of taking the value, when a test makes the queue refuse it. */
    var trySendRefusal: StreamSend.NotSent? = null

    /** The most bytes one value may take: a larger one is refused as too large, as the core refuses one over 1 MiB. */
    var valueMaxBytes = Int.MAX_VALUE

    /** Runs once the bytes of a send or try-send were taken, before it answers: the window a test races a second call in. */
    var afterTaken: () -> Unit = {}

    /** Takes [value] whole, as a send queue with room does. */
    override fun <T> trySend(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
    ): StreamSend {
        trySendRefusal?.let { return it }
        val encoded = encoded(value, encoder) ?: return StreamSend.NotSent.TooLarge(tooLarge(value, encoder), valueMaxBytes)
        return when (val taken = take(encoded, fin = end == SendEnd.Finish).also { afterTaken() }) {
            StreamWrite.Written -> StreamSend.Sent
            is StreamWrite.NotWritten.PeerStopped -> StreamSend.NotSent.PeerStopped(taken.code)
            is StreamWrite.NotWritten.ConnectionEnded -> StreamSend.NotSent.ConnectionEnded(taken.end)
            is StreamWrite.NotWritten.DeadlinePassed -> StreamSend.NotSent.Finished
            StreamWrite.NotWritten.Finished -> StreamSend.NotSent.Finished
            StreamWrite.NotWritten.SenderBusy -> StreamSend.NotSent.SenderBusy
            is StreamWrite.NotWritten.TooLarge -> StreamSend.NotSent.TooLarge(taken.neededBytes, taken.maxBytes)
        }
    }

    /** Encodes [value] as the core does, all of it or none, and takes the bytes whole. */
    override suspend fun <T> send(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
        policy: WritePolicy,
    ): StreamWrite {
        refuseWith?.let { return it }
        val encoded = encoded(value, encoder) ?: return StreamWrite.NotWritten.TooLarge(tooLarge(value, encoder), valueMaxBytes)
        return take(encoded, fin = end == SendEnd.Finish).also { afterTaken() }
    }

    /** [value] encoded and flipped, or null past [valueMaxBytes]. An encoder that states its size must write that many. */
    private fun <T> encoded(
        value: T,
        encoder: Encoder<T>,
    ): ReadBuffer? {
        val stated = encoder.wireSize(value, EncodeContext.Empty)
        val room =
            when (stated) {
                is WireSize.Exact -> stated.bytes
                WireSize.BackPatch -> maxOf(encoder.sizeHint(value, EncodeContext.Empty), 4096)
            }
        if (stated is WireSize.Exact && stated.bytes > valueMaxBytes) return null
        val encoded = BufferFactory.Default.allocate(room)
        encoder.encode(encoded, value, EncodeContext.Empty)
        if (stated is WireSize.Exact) check(encoded.position() == stated.bytes) { "the encoder stated ${stated.bytes} bytes and wrote ${encoded.position()}" }
        if (encoded.position() > valueMaxBytes) return null
        encoded.resetForRead()
        return encoded
    }

    private fun <T> tooLarge(
        value: T,
        encoder: Encoder<T>,
    ): Int =
        when (val stated = encoder.wireSize(value, EncodeContext.Empty)) {
            is WireSize.Exact -> stated.bytes
            WireSize.BackPatch -> valueMaxBytes + 1
        }

    override fun tryFinish(): StreamSend {
        trySendRefusal?.let { return it }
        finishes++
        (double as? PeerSees)?.finished()
        return StreamSend.Sent
    }

    override fun lend(size: Int): LentBuffer = throw UnsupportedOperationException("HTTP/3 writes")

    override fun trySend(lent: LentBuffer): LentSend = throw UnsupportedOperationException("HTTP/3 writes")

    override fun tryFinish(lent: LentBuffer): LentSend = throw UnsupportedOperationException("HTTP/3 writes")

    override suspend fun send(
        lent: LentBuffer,
        policy: WritePolicy,
    ): LentSend = throw UnsupportedOperationException("HTTP/3 writes")

    override suspend fun sendAndFinish(
        lent: LentBuffer,
        policy: WritePolicy,
    ): LentSend = throw UnsupportedOperationException("HTTP/3 writes")
}

/** Both directions of [double] as a 5.0 bidirectional [QuicStream]. */
internal class FakeStream(
    id: Long,
    double: ByteStream,
    origin: QuicStreamOrigin = QuicStreamOrigin.Confirmed,
) : QuicStream {
    override val id: QuicStreamId = QuicStreamId(id)
    override val send: FakeSend = FakeSend(id, double)
    override val receive: FakeReceive = FakeReceive(id, double, origin)
}

/** A stream the peer opened, shaped by its id as the core shapes it: both directions, or the receiving one alone. */
internal fun peerStream(
    id: Long,
    double: ByteStream,
    origin: QuicStreamOrigin = QuicStreamOrigin.Confirmed,
): QuicIncomingStream = if (QuicStreamId(id).isUnidirectional) FakeReceive(id, double, origin) else FakeStream(id, double, origin)

/**
 * A 5.0 [QuicConnection] whose streams are scripted: [openSendStream] hands out [outgoing] in order and [openStream]
 * [bidi]; [handleStreams] runs its handler for every stream of [incoming], all at once as the core interleaves them, and
 * returns once [incoming] has completed and every handler has returned: a finite [incoming] is the connection ending.
 * A close is recorded in [closeErrorCode] (its application error, `0` for any other close) and ends nothing.
 */
internal class FakeQuicConnection(
    private val outgoing: ArrayDeque<QuicSendStream> = ArrayDeque(),
    private val incoming: Flow<QuicIncomingStream> = emptyList<QuicIncomingStream>().asFlow(),
    private val bidi: ArrayDeque<QuicStream> = ArrayDeque(),
    override val bufferFactory: BufferFactory = BufferFactory.Default,
    /** What every open answers instead of a stream, for a connection that ended before the endpoint opened any. */
    private val opens: Opens = Opens.Scripted,
    /** The connection's datagrams: a [FakeDatagrams] a test scripts, or none, which throws on any use. */
    override val datagrams: QuicDatagrams = NoDatagrams,
) : QuicConnection {
    /** How the fake answers an open. */
    sealed interface Opens {
        /** From [outgoing] and [bidi]. */
        data object Scripted : Opens

        /** Not at all: the connection had ended, as [end] says. */
        class Ended(
            val end: QuicConnectionEnd,
        ) : Opens
    }

    constructor(
        outgoing: ArrayDeque<QuicSendStream>,
        incoming: List<QuicIncomingStream>,
        bidi: ArrayDeque<QuicStream> = ArrayDeque(),
        bufferFactory: BufferFactory = BufferFactory.Default,
        datagrams: QuicDatagrams = NoDatagrams,
    ) : this(outgoing, incoming.asFlow(), bidi, bufferFactory, Opens.Scripted, datagrams)

    override val identity: QuicConnectionIdentity = QuicConnectionIdentity(QuicSessionId("fake"), QuicWireConnectionId.Known("fake"))
    override val handshake: QuicHandshakeFacts =
        QuicHandshakeFacts(
            HTTP3_ALPN,
            QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.NoTicketOffered),
            QuicPeerLeaf.NotPresented,
        )

    /** The application error code of the endpoint's CONNECTION_CLOSE (RFC 9114 §8), or `0` for a close without one. */
    val closeErrorCode = CompletableDeferred<Long>()

    val remainingUniStreams: Int get() = outgoing.size

    override fun life(): QuicConnectionLife = QuicConnectionLife.Open

    /** Completed once [incoming] has run out: the connection's end, while its handlers may still be running. */
    private val ended = CompletableDeferred<QuicConnectionEnd>()

    override suspend fun awaitEnd(): QuicConnectionEnd = ended.await()

    override suspend fun openStream(): StreamOpen<QuicStream> =
        if (bidi.isEmpty()) {
            throw UnsupportedOperationException(
                "no scripted bidirectional stream",
            )
        } else {
            StreamOpen.opened(bidi.removeFirst())
        }

    override suspend fun <R> openStream(block: suspend (QuicStream) -> R): StreamOpen<R> =
        throw UnsupportedOperationException("HTTP/3 opens plain streams")

    override suspend fun openSendStream(): StreamOpen<QuicSendStream> =
        when (opens) {
            Opens.Scripted -> StreamOpen.opened(outgoing.removeFirst())
            is Opens.Ended -> StreamOpen.notOpened(StreamOpen.NotOpened.ConnectionEnded(opens.end))
        }

    override suspend fun <R> openSendStream(block: suspend (QuicSendStream) -> R): StreamOpen<R> =
        throw UnsupportedOperationException("HTTP/3 opens plain streams")

    override suspend fun handleStreams(handler: suspend (QuicIncomingStream) -> Unit): QuicConnectionEnd {
        coroutineScope {
            incoming.collect { stream ->
                launch {
                    try {
                        handler(stream)
                    } finally {
                        // The core completes a stream once its handler returns: what was kept unread goes.
                        when (stream) {
                            is FakeStream -> stream.receive.dropKept()
                            is FakeReceive -> stream.dropKept()
                            else -> Unit
                        }
                    }
                }
            }
            ended.complete(ENDED)
        }
        return ENDED
    }

    override suspend fun close(choice: QuicCloseChoice): QuicCloseOutcome {
        closeErrorCode.complete(
            when (choice) {
                is QuicCloseChoice.Immediate -> choice.error.code
                is QuicCloseChoice.Graceful -> 0L
            },
        )
        return QuicCloseOutcome.Immediate
    }

    override suspend fun stats(): QuicStatsRead = QuicStatsRead.Ended

    private companion object {
        val ENDED: QuicConnectionEnd = QuicConnectionEnd.ByPeerTransport(QuicError.NoError)
    }
}

/** The datagrams of a connection HTTP/3 alone runs: it sends and receives none. */
internal object NoDatagrams : QuicDatagrams {
    override fun send(payload: ReadBuffer): DatagramSend = throw UnsupportedOperationException("HTTP/3 sends no datagrams")

    override fun <T> send(
        value: T,
        encoder: Encoder<T>,
    ): DatagramSend = throw UnsupportedOperationException("HTTP/3 sends no datagrams")

    override suspend fun <R> receive(block: (QuicDatagramBatch) -> R): DatagramReceive<R> =
        throw UnsupportedOperationException("HTTP/3 receives no datagrams")
}

/** The client role bootstrapped over [connection] in [scope], as [withHttp3] does, without the block's close. */
internal suspend fun bootstrapClient(
    scope: CoroutineScope,
    connection: QuicConnection,
    config: TransportConfig = TransportConfig(),
    maxPushId: Long = -1,
): Http3Connection = Http3Connection.bootstrap(scope, QuicLink(connection, config), config, maxPushId)
