package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.webtransport.LinkDatagrams
import com.ditchoom.http.h3.webtransport.linkDatagrams
import com.ditchoom.io.Arrival
import com.ditchoom.io.Deadline
import com.ditchoom.io.IoDsl
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.datagram.DatagramNegotiation
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.CloseCode
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.BesideTheVpn
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.EncodedDatagramNegotiation
import com.ditchoom.quic.FrameSlot
import com.ditchoom.quic.Gone
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.NextFrame
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.PeerAnswering
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseText
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicConnectionIdentity
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicFrameFailure
import com.ditchoom.quic.QuicFullHandshakeReason
import com.ditchoom.quic.QuicHandshakeFacts
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicMigration
import com.ditchoom.quic.QuicNetwork
import com.ditchoom.quic.QuicPeerLeaf
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.QuicStaysBecause
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamClosedException
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.QuicStreamSide
import com.ditchoom.quic.QuicWireConnectionId
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamPriority
import com.ditchoom.quic.StreamReceive
import com.ditchoom.quic.StreamRoom
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.WaitEnd
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.session.QuicSessionId
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.StreamOnThrow
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// The 5.0 stream and connection fakes HTTP/3's unit tests drive the production seam (QuicLink, H3Stream) with. A
// stream fake is a 5.0 QuicReceiveStream / QuicSendStream / QuicStream over one of the transport doubles in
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
    val end: QuicConnectionEnd = QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.NoError),
) : Exception("connection closed with the stream unfinished")

/**
 * The peer resetting the stream with [code]: a double's read throws it, and the 5.0 fake answers
 * [ScopedRead.End.PeerReset] carrying [code], as the core does. A double that answers [End.PeerReset] instead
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
    private val double: OwnedStream,
    /** What a frame a receive refuses stops the stream with: the code HTTP/3 gives the connection. */
    private val brokenFrame: QuicAppErrorCode = QuicAppErrorCode(Http3ErrorCode.FRAME_ERROR),
    /** What the waits of its reads are measured on: a test whose time moves gives its own. */
    override val clock: Clock = StillClock,
) : SeamReceiveStream() {
    override val id: QuicStreamId = QuicStreamId(id)
    override val readPolicy: Deadline = Deadline.Within(15.seconds)

    /** Whether [stop] was called: the core then refuses every later read, as this fake does. */
    private var stopped = Stopped.No

    private enum class Stopped { No, Yes }

    /** What a keeping read's block left unread: the start of what the next read is shown. */
    private var kept: Kept = Kept.Nothing

    /** The most bytes kept for one read, or for one frame of a receive. */
    var mostHeld = 0
        private set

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

    override suspend fun readNext(policy: Deadline): Any = readNextKeeping(WaitEnd.of(policy.toDuration(), clock), ReadAtLeast.Any)

    /** As the core answers: the kept bytes and what came after in one buffer, or the end while fewer are kept. */
    override suspend fun readNextKeeping(
        until: WaitEnd,
        atLeast: ReadAtLeast,
    ): Any = keptAtLeast(until, atLeast.bytes.toIntClamped())

    private suspend fun keptAtLeast(
        until: WaitEnd,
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
                is Over.With -> return if (have is Kept.Bytes) ScopedRead.EndedShort(ended.end) else ended.end
                Over.No -> Unit
            }
            when (val more = fromDouble(until)) {
                is ReadBuffer -> kept = Kept.Bytes(joined(have, more).also { mostHeld = maxOf(mostHeld, it.remaining()) })
                is ScopedRead.End -> over = Over.With(more)
                else -> return more
            }
        }
    }

    private suspend fun fromDouble(until: WaitEnd): Any {
        val result =
            try {
                double.read(until.left(clock))
            } catch (e: TimeoutCancellationException) {
                // A parent's deadline cancels this reader with its own timeout: that stays a cancellation.
                currentCoroutineContext().ensureActive()
                return ScopedRead.DeadlinePassed
            } catch (closed: kotlinx.coroutines.channels.ClosedReceiveChannelException) {
                // The stream was stopped while this read waited: the core answers it as closed.
                throw QuicStreamClosedException(id.id, QuicStreamSide.Read)
            } catch (gone: PeerConnectionGone) {
                return ScopedRead.End.ConnectionEnded(gone.end)
            } catch (reset: PeerStreamReset) {
                return ScopedRead.End.PeerReset(QuicAppErrorCode(reset.code))
            }
        return result.fold(
            ok = { it },
            no = {
                if (it is End.PeerReset) {
                    ScopedRead.End.PeerReset(it.code as? QuicAppErrorCode ?: QuicAppErrorCode(Http3ErrorCode.REQUEST_CANCELLED))
                } else {
                    ScopedRead.End.PeerFinished
                }
            },
        )
    }

    private fun joined(
        have: Kept,
        more: ReadBuffer,
    ): ReadBuffer =
        when (have) {
            Kept.Nothing -> more
            is Kept.Bytes -> {
                val both = FixtureBuffers.allocate((have.bytes.remaining() + more.remaining()).bytes)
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

    /** What a receive answers its frames in, as the core's stream holds them. */
    private val received = FrameSlot()

    /** As the core answers: a frame whole in the kept bytes, decoded in place, or why there is none. */
    override suspend fun <T> receiveNext(
        decoder: Decoder<T>,
        framing: FrameDetector,
        maxFrameBytes: ByteCount,
        until: WaitEnd,
    ): NextFrame<T> {
        // The core's bound: a frame is assembled in at most MAX_FRAME_BYTES; any other bound is refused, nothing read.
        if (maxFrameBytes < 1.bytes || maxFrameBytes > com.ditchoom.quic.QuicReadSeam.MAX_FRAME_BYTES.bytes) {
            return ScopedRead.Broken(
                QuicFrameFailure.BoundOutOfRange(
                    maxFrameBytes,
                    com.ditchoom.quic.QuicReadSeam.MAX_FRAME_BYTES.bytes,
                ),
            )
        }
        val bound = maxFrameBytes
        var need = 1
        while (true) {
            val got = keptAtLeast(until, need)
            if (got !is ReadBuffer) {
                val have = kept
                return if (got is ScopedRead.EndedShort && got.end == ScopedRead.End.PeerFinished && have is Kept.Bytes) {
                    ScopedRead.Broken(
                        QuicFrameFailure.Truncated(
                            have.bytes
                                .remaining()
                                .toLong()
                                .bytes,
                        ),
                    )
                } else {
                    got as ScopedRead.NoData
                }
            }
            when (val frame = frameAt(got, decoder, framing, bound.toIntClamped())) {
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
                    return received.holding(frame.value)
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

    /** A read waiting looks once at what QUIC holds before the stream is stopped: the peer's held bytes go to it, and only an empty stream is stopped. */
    override fun stopAfterLooking(code: QuicAppErrorCode) {
        if ((double as? ConnectStreamPeer)?.turn() == true) return
        stop(code)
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

private val AtOnce: suspend (bytes: Int) -> Unit = {}

/** The sending direction of [double] as a 5.0 [QuicSendStream]: every write is taken whole. */
internal class FakeSend(
    id: Long,
    private val double: OwnedStream,
) : SeamSendStream() {
    override val id: QuicStreamId = QuicStreamId(id)
    override val writePolicy: Deadline = Deadline.Within(15.seconds)

    /** Completed by a test to let the writes it holds go: until then every write waits, as one QUIC has no room for does. */
    var writeGate: CompletableDeferred<Unit>? = null

    /** The number of encoded values ([writeValue]) taken before [writeGate] holds the next one: a request's head and its first pieces go, the rest wait. */
    var gateAfterValues: Int = Int.MAX_VALUE
    private var valueWrites = 0

    /** Returns once the peer has room for that many bytes more: how fast an encoded value ([writeValue]) is taken. */
    var pace: suspend (bytes: Int) -> Unit = AtOnce

    /** Completed when a write first waits at [writeGate]: the moment a test may deliver what arrives while it waits. */
    val gateReached = CompletableDeferred<Unit>()

    /** What the next write answers instead of taking the bytes, when a test makes the peer refuse them. */
    var refuseWith: StreamWrite.NotWritten? = null
    var finishRefusal: StreamWrite.NotWritten? = null
    var finishes = 0

    override suspend fun write(
        bytes: ReadBuffer,
        end: SendEnd,
        policy: Deadline,
    ): StreamWrite {
        writeGate?.await()
        if (resetByUs) return Gone.Finished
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
            return Gone.ConnectionEnded(gone.end)
        }
        return StreamWrite.Written
    }

    /** When set, the FIN waits here (and [finishReached] says that it does): a test cancels a request whose end is going out. */
    var finishGate: CompletableDeferred<Unit>? = null
    val finishReached = CompletableDeferred<Unit>()

    override suspend fun writeEnd(policy: Deadline): StreamWrite {
        finishes++
        finishGate?.let {
            finishReached.complete(Unit)
            it.await()
        }
        finishRefusal?.let { return it }
        (double as? PeerSees)?.finished()
        return StreamWrite.Written
    }

    private var resetByUs = false

    override fun reset(code: QuicAppErrorCode) {
        (double as? PeerSees)?.reset(code.value)
        // As a real stack does: a write parked for room has nothing left to wait for, and is woken (see writes below).
        resetByUs = true
        writeGate?.complete(Unit)
    }

    /** What the HTTP/3 layer asked of this stream's scheduling, in order: the fake has no scheduler, a test reads this. */
    val priorities: MutableList<StreamPriority> = mutableListOf()

    override fun reprioritize(priority: StreamPriority) {
        priorities += priority
    }

    /** Takes [value] whole, as a send queue with room does: how a WebTransport stream's header is queued at its open. */
    override fun <T> tryWriteValue(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
    ): StreamSend {
        if (resetByUs) return Gone.Finished
        // No room now: [writeValue] waits for it, and [write] for the gate, whichever value it is.
        if (encoder === Bytes && writeGate?.isCompleted == false) return NotNow.WindowFull { StreamRoom.Room }
        if (pace !== AtOnce || (writeGate != null && valueWrites >= gateAfterValues)) return NotNow.WindowFull { StreamRoom.Room }
        valueWrites++
        val encoded = FixtureBuffers.allocate((encoder.sizeHint(value, EncodeContext.Empty)).bytes)
        encoder.encode(encoded, value, EncodeContext.Empty)
        encoded.resetForRead()
        return when (val taken = take(encoded, fin = end == SendEnd.Finish)) {
            StreamWrite.Written -> StreamSend.Queued
            is Gone.PeerStopped -> Gone.PeerStopped(taken.code)
            is Gone.ConnectionEnded -> Gone.ConnectionEnded(taken.end)
            is Gone.DeadlinePassed -> Gone.Finished
            Gone.Finished -> Gone.Finished
            NotNow.SenderBusy -> NotNow.SenderBusy
            is NeverThis.TooLarge -> NeverThis.TooLarge(taken.neededBytes, taken.maxBytes)
        }
    }

    /** Encodes [value] as the core does, all of it or none, and takes the bytes whole: the encoder must state its size. */
    override suspend fun <T> writeValue(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
        policy: Deadline,
    ): StreamWrite {
        if (++valueWrites > gateAfterValues && writeGate != null) {
            gateReached.complete(Unit)
            writeGate?.await()
        }
        if (resetByUs) return Gone.Finished
        refuseWith?.let { return it }
        val size = encoder.wireSize(value, EncodeContext.Empty).min
        val encoded = FixtureBuffers.allocate(size)
        encoder.encode(encoded, value, EncodeContext.Empty)
        check(encoded.position() == size.toIntOrThrow()) { "the encoder stated $size bytes and wrote ${encoded.position()}" }
        encoded.resetForRead()
        pace(encoded.remaining())
        return take(encoded, fin = end == SendEnd.Finish)
    }

    override fun tryWriteEnd(): StreamSend = throw UnsupportedOperationException("HTTP/3 writes")
}

/** Both directions of [double] as a 5.0 bidirectional [QuicStream]. */
@OptIn(InternalSocketApi::class)
internal class FakeStream(
    id: Long,
    double: OwnedStream,
    clock: Clock = StillClock,
) : QuicStream {
    override val id: QuicStreamId = QuicStreamId(id)
    override val send: FakeSend = FakeSend(id, double)
    override val receive: FakeReceive = FakeReceive(id, double, clock = clock)
}

/** A stream the peer opened, shaped by its id as the core shapes it: both directions, or the receiving one alone. */
internal fun peerStream(
    id: Long,
    double: OwnedStream,
    clock: Clock = StillClock,
): QuicIncomingStream = if (QuicStreamId(id).isUnidirectional) FakeReceive(id, double, clock = clock) else FakeStream(id, double, clock)

/**
 * A 5.0 [QuicConnection] whose streams are scripted: [openSendStream] hands out [outgoing] in order and [openStream]
 * [bidi]; [acceptEachStream] runs its handler for every stream of [incoming], all at once as the core interleaves them, and
 * returns once [incoming] has completed and every handler has returned: a finite [incoming] is the connection ending.
 * A close is recorded in [closeErrorCode] (its application error, `0` for any other close) and ends nothing.
 *
 * Its default memory is the garbage collector's: a wasm linear buffer is freed only by its owner, and the module's tests
 * share one linear memory. [Http3BufferReturnTests] passes a tracking factory and holds the connection to freeing all it takes.
 */
@OptIn(ExperimentalAtomicApi::class, InternalSocketApi::class)
internal class FakeQuicConnection(
    private val outgoing: ArrayDeque<QuicSendStream> = ArrayDeque(),
    private val incoming: Flow<QuicIncomingStream> = emptyList<QuicIncomingStream>().asFlow(),
    private val bidi: ArrayDeque<QuicStream> = ArrayDeque(),
    override val bufferFactory: BufferFactory = BufferFactory.managed(),
    /** What every open answers instead of a stream, for a connection that ended before the endpoint opened any. */
    private val opens: Opens = Opens.Scripted,
    /** The connection's datagrams: a [FakeDatagrams] a test scripts, or none, which throws on any use. */
    datagrams: FakeDatagrams = NoDatagrams,
    /** What the connection's own coroutines run on: a real thread unless a virtual-clock test gives it its scheduler's. */
    override val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : QuicConnection,
    BesideTheVpn {
    /** A VPN came up beside the network the connection is on. */
    var overtaken = false

    override fun isBesideVpn(): Boolean = overtaken

    override val datagrams: DatagramNegotiation =
        when (datagrams) {
            NoDatagrams -> DatagramNegotiation.NotNegotiated
            else -> DatagramNegotiation.Negotiated(datagrams)
        }

    @InternalQuicApi
    override val encodedDatagrams: EncodedDatagramNegotiation =
        when (datagrams) {
            NoDatagrams -> EncodedDatagramNegotiation.NotNegotiated
            else -> EncodedDatagramNegotiation.Negotiated(datagrams)
        }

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
        bufferFactory: BufferFactory = BufferFactory.managed(),
        datagrams: FakeDatagrams = NoDatagrams,
    ) : this(outgoing, incoming.asFlow(), bidi, bufferFactory, Opens.Scripted, datagrams)

    override val identity: QuicConnectionIdentity = QuicConnectionIdentity(QuicSessionId("fake"), QuicWireConnectionId.Known("fake"))
    override val handshake: QuicHandshakeFacts =
        QuicHandshakeFacts(
            Http3Alpn,
            QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.NoTicketOffered),
            QuicPeerLeaf.NotPresented,
            QuicMigration.EngineCannot,
        )

    /** The application error code of the endpoint's CONNECTION_CLOSE (RFC 9114 §8), or `0` for a close without one. */
    val closeErrorCode = CompletableDeferred<Long>()

    val remainingUniStreams: Int get() = outgoing.size

    private val scriptedBidi: List<QuicStream> = bidi.toList()

    /** As the core does when a connection is gone: the bytes each stream kept unread are dropped. */
    fun dropKept() {
        for (stream in scriptedBidi) (stream as? FakeStream)?.receive?.dropKept()
    }

    override val answering: MutableStateFlow<PeerAnswering> = MutableStateFlow(PeerAnswering.NotWatched)

    override val network: QuicNetwork = QuicNetwork.Stays(QuicStaysBecause.CallersSocket)

    override fun life(): QuicConnectionLife = QuicConnectionLife.Open

    /** Completed once [incoming] has run out: the connection's end, while its handlers may still be running. */
    private val ended = CompletableDeferred<QuicConnectionEnd>()

    init {
        if (opens is Opens.Ended) ended.complete(opens.end)
    }

    override suspend fun awaitQuicEnd(): QuicConnectionEnd = ended.await()

    override fun onEnded(action: () -> Unit) {
        ended.invokeOnCompletion { action() }.let { }
    }

    private var bidiCredits = Semaphore(Int.MAX_VALUE)

    /** The peer lets this side have [streams] bidirectional streams open until it grants more: an open waits for credit, as QUIC's does. */
    fun limitBidiStreamsTo(streams: Int) {
        // A semaphore has a permit at least: with no stream allowed, the one it has is taken.
        bidiCredits = if (streams == 0) Semaphore(1, acquiredPermits = 1) else Semaphore(streams)
    }

    /** The peer's MAX_STREAMS: one more bidirectional stream may be opened. */
    fun grantBidiStream() = bidiCredits.release()

    /** How many opens wait for credit now: a test learns that a call reached its open without guessing how long that takes. */
    val opensWaiting = MutableStateFlow(0)

    override suspend fun open(wait: Deadline): Outcome<QuicStream, StreamNotOpened> {
        if (bidiCredits.tryAcquire()) return openScripted()
        opensWaiting.update { it + 1 }
        try {
            // As QUIC's own: an open that waits for credit ends with its connection.
            return coroutineScope {
                val credit = async(start = CoroutineStart.UNDISPATCHED) { bidiCredits.acquire() }
                try {
                    select {
                        credit.onAwait { openScripted() }
                        ended.onAwait { Outcome.failed(StreamNotOpened.ConnectionEnded(it.asEnd())) }
                    }.also { opened -> opened.fold({ }, { giveBack(credit) }) }
                } catch (e: CancellationException) {
                    giveBack(credit)
                    throw e
                }
            }
        } finally {
            opensWaiting.update { it - 1 }
        }
    }

    /** Credit that came to an open that left is the next one's; an open that is still waiting takes none. */
    private suspend fun giveBack(credit: Deferred<Unit>) =
        withContext(NonCancellable) {
            credit.cancel()
            credit.join()
            if (!credit.isCancelled) bidiCredits.release()
        }

    private fun openScripted(): Outcome<QuicStream, StreamNotOpened> =
        if (bidi.isEmpty()) {
            throw UnsupportedOperationException(
                "no scripted bidirectional stream",
            )
        } else {
            Outcome.ok(bidi.removeFirst())
        }

    override suspend fun <R> openStreamBlock(
        wait: Deadline,
        onThrow: StreamOnThrow,
        block: @IoDsl suspend QuicStream.() -> R,
    ): Outcome<R, StreamNotOpened> = throw UnsupportedOperationException("HTTP/3 opens plain streams")

    override suspend fun openUni(wait: Deadline): Outcome<QuicSendStream, StreamNotOpened> =
        when (opens) {
            Opens.Scripted -> Outcome.ok(outgoing.removeFirst())
            is Opens.Ended -> Outcome.failed(StreamNotOpened.ConnectionEnded(opens.end.asEnd()))
        }

    override suspend fun <R> openSendStreamBlock(
        wait: Deadline,
        onThrow: StreamOnThrow,
        block: @IoDsl suspend QuicSendStream.() -> R,
    ): Outcome<R, StreamNotOpened> = throw UnsupportedOperationException("HTTP/3 opens plain streams")

    override suspend fun acceptEach(each: suspend (QuicStream) -> Unit): End = accepting(bidiIn, each)

    override suspend fun acceptUniEach(each: suspend (QuicReceiveStream) -> Unit): End = accepting(uniIn, each)

    private val bidiIn = Channel<QuicStream>(Channel.UNLIMITED)
    private val uniIn = Channel<QuicReceiveStream>(Channel.UNLIMITED)
    private val routing = AtomicInt(0)

    /**
     * Runs [each] for every stream of one kind of [incoming], all at once, and returns once [incoming] has run out and every
     * handler has returned. [incoming] is collected once, by whichever accept loop asks first, and shared out by kind.
     */
    private suspend fun <S : QuicIncomingStream> accepting(
        kind: Channel<S>,
        each: suspend (S) -> Unit,
    ): End {
        coroutineScope {
            if (routing.compareAndSet(0, 1)) {
                launch {
                    incoming.collect { stream ->
                        when (stream) {
                            is QuicStream -> bidiIn.send(stream)
                            is QuicReceiveStream -> uniIn.send(stream)
                        }
                    }
                    bidiIn.close()
                    uniIn.close()
                    ended.complete(ENDED)
                }
            }
            for (stream in kind) {
                launch {
                    try {
                        each(stream)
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
        }
        return ENDED.asEnd()
    }

    override suspend fun acceptEachStreamBlock(
        onThrow: StreamOnThrow,
        handler: @IoDsl suspend QuicIncomingStream.() -> Unit,
    ): End {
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
        return ENDED.asEnd()
    }

    /** How many times it was closed, by an app's [close] or an owner's [closeAs]: a second one is harmless to the connection and shows two owners that each thought it theirs. */
    var closes = 0
        private set

    override suspend fun close(
        code: CloseCode,
        within: Duration,
    ): ShutdownReport = closed(code.code)

    override suspend fun close(
        code: CloseCode,
        text: QuicCloseText,
        within: Duration,
    ): ShutdownReport = closed(code.code)

    @InternalQuicApi
    override suspend fun closeAs(
        how: Shutdown,
        by: CloseAsker,
        why: UnfinishedWhy,
    ): ShutdownReport = closed(0L)

    private fun closed(code: Long): ShutdownReport {
        closes++
        closeErrorCode.complete(code)
        // A closed connection is an ended one: whoever waits for its end hears it.
        ended.complete(QuicConnectionEnd.Closed.ByUs.App(QuicError.NoError))
        return ShutdownReport.Clean.Confirmed
    }

    override suspend fun abort(code: CloseCode) {
        closeErrorCode.complete(code.code)
    }

    override suspend fun abort(
        code: CloseCode,
        text: QuicCloseText,
    ) {
        closeErrorCode.complete(code.code)
    }

    override suspend fun stats(): QuicStatsRead = QuicStatsRead.Ended

    private companion object {
        val ENDED: QuicConnectionEnd = QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.NoError)
    }
}

/** A link's negotiated datagrams, which a test that sends or routes datagrams requires. */
internal fun QuicLink.carried(): LinkDatagrams.Negotiated = kotlin.test.assertIs<LinkDatagrams.Negotiated>(linkDatagrams())

/** The datagrams of a connection whose peer carries none: [FakeQuicConnection] answers [DatagramNegotiation.NotNegotiated] for it. */
internal object NoDatagrams : FakeDatagrams()

/** The client role bootstrapped over [connection] in [scope], as a connect does, without the block's close. */
internal suspend fun bootstrapClient(
    scope: CoroutineScope,
    connection: QuicConnection,
    config: TransportConfig = TransportConfig.Default.leaked(),
): Http3Connection = Http3Connection.bootstrap(scope, QuicLink(connection, config), config)

/** The client role over [link] for [block], then its connection closed: gracefully after a return, at once after a throw. */
internal suspend fun <R> runHttp3Client(
    link: QuicLink,
    config: TransportConfig,
    block: suspend Http3Connection.() -> R,
): R =
    try {
        coroutineScope {
            var returned = false
            try {
                Http3Connection.bootstrap(this, link, config).block().also { returned = true }
            } finally {
                withContext(NonCancellable) {
                    link.connection.closeAs(
                        if (returned) Shutdown.Graceful() else Shutdown.Immediate,
                        CloseAsker.App,
                        UnfinishedWhy.Immediate,
                    )
                }
            }
        }
    } finally {
        link.releasePool()
    }

/** A stream the peer opened, as HTTP/3 is handed it once its handshake is confirmed: both directions, or the receiving one alone. */
internal fun h3StreamOf(
    stream: QuicIncomingStream,
    buffers: BufferFactory,
    config: TransportConfig,
    watch: HttpWatch = HttpWatch.Off,
): H3Stream =
    when (stream) {
        is QuicStream -> H3Stream.both(stream, buffers, config, watch)
        is QuicReceiveStream -> H3Stream.arrivedUni(Arrival.Confirmed(stream), buffers, config, watch)
    }

/** For a server on a fake connection: its handlers run on the caller's own dispatcher, so no other thread decides the test. */
internal suspend fun TransportConfig.inCallersSteps(): TransportConfig =
    withWorkers(currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher)
