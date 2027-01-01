@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.h3.webtransport.RawStream
import com.ditchoom.http.h3.webtransport.StreamHandOver
import com.ditchoom.http.tell
import com.ditchoom.io.Arrival
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ReplaySafe
import com.ditchoom.io.Resettable
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.chunk.PoolBackedMemory
import com.ditchoom.io.chunk.keepNothing
import com.ditchoom.io.within
import com.ditchoom.outcome.End
import com.ditchoom.quic.BesideTheVpn
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.NextFrame
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.ObservableQuicLink
import com.ditchoom.quic.PeerAnswering
import com.ditchoom.quic.PeerRoom
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicName
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamClosedException
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamReadException
import com.ditchoom.quic.QuicStreamSide
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamPriority
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.WaitEnd
import com.ditchoom.quic.withoutInterceptors
import com.ditchoom.sansio.Where
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

// The one place HTTP/3 touches QUIC: QuicLink is the connection, H3Stream a stream. Everything else in this module
// speaks H3Stream and HTTP/3's own failures, never a QUIC call.

/**
 * HTTP/3's view of one QUIC connection: its streams as [H3Stream]s, the pool every HTTP/3 buffer comes from, and the
 * close HTTP/3 aborts with. The pool takes its memory from the connection's own factory.
 */
internal class QuicLink(
    given: QuicConnection,
    private val config: TransportConfig,
) {
    /**
     * The QUIC connection, without the interceptors of [config] that wrap its stream opens: HTTP/3's own streams (control, QPACK,
     * request, WebTransport) are not opens an application's interceptor sees; its requests and sessions are, one level up.
     * QuicSeamWebTransport.kt, the seam's second file, reaches the datagrams through it.
     */
    internal val connection: QuicConnection = given.withoutInterceptors()

    /** What this connection tells its config's observer: nothing, or facts about [watch]'s link. */
    internal val watch: HttpWatch =
        h3Watch(config).also { watch ->
            // The QUIC connection says its own name when it was built watched: this connection joins it, once.
            when (val below = (connection as? ObservableQuicLink)?.name) {
                is QuicName.Named -> watch.tell { Joined(it, below.link) }
                QuicName.Unnamed, null -> Unit
            }
        }

    /**
     * Every buffer HTTP/3 allocates for this connection; shared by its concurrent readers and writers. A factory that is itself
     * a pool, or a memory backed by one (what a managed factory is staged over), is used as it is: a pool made over a pool hands out
     * the inner pool's buffers, which cannot then be released to the outer one.
     */
    val pool: BufferPool = poolOver(connection.bufferFactory)

    /**
     * Frees what the [pool] holds idle, once the connection's role has returned and no reader is left to release into it.
     * Pooled memory is the platform's own (a wasm linear buffer, a native allocation), which no collector reclaims.
     */
    @OptIn(InternalIoApi::class)
    fun releasePool() {
        // The connection's factory may itself be a pool, or sit over one, which is the process's or the application's, not this link's to trim.
        if (pool !== connection.bufferFactory && !(connection.bufferFactory is PoolBackedMemory)) pool.keepNothing()
    }

    /** The connection's factory, handed to applications that write request and response bodies. */
    val bufferFactory: BufferFactory get() = connection.bufferFactory

    /** The clock the connection's config measures its waits on: a simulation's virtual time moves it. */
    @com.ditchoom.sansio.ExperimentalSansIoApi
    val clock: com.ditchoom.sansio.Clock get() = config.clock

    /** Where this connection's ending work runs when its caller has gone: the config's. */
    @OptIn(InternalIoApi::class)
    val endWork: CoroutineDispatcher get() = config.endWork

    /** [PeerRoom.heldBack] of the connection; never for one that does not say. */
    fun heldBack(): Duration =
        when (val said = connection) {
            is PeerRoom -> said.heldBack()
            else -> Duration.ZERO
        }

    /** [PeerRoom.givesRoom] of the connection; always for one that does not say. */
    fun givesRoom(): Boolean =
        when (val said = connection) {
            is PeerRoom -> said.givesRoom()
            else -> true
        }

    /** [BesideTheVpn.isBesideVpn] of the connection; never for one that does not say. */
    fun isBesideVpn(): Boolean =
        when (val said = connection) {
            is BesideTheVpn -> said.isBesideVpn()
            else -> false
        }

    /** [QuicConnection.answering] of the connection. */
    val answering: StateFlow<PeerAnswering> get() = connection.answering

    /** The connection's HTTP datagrams, by the request stream they belong to. */
    val datagramRoutes = HttpDatagramRoutes(this)

    /** The streams this side read no further because the peer sent too much to ignore on them. */
    val givenUp = StreamsGivenUp(config.clock)

    /**
     * Opens a bidirectional stream, or raises the connection's end or the open's passed deadline. [abandoned] is told when its
     * reading ends early.
     */
    suspend fun openStream(abandoned: ReceiveAbandoned): H3Stream =
        connection.open().fold(
            { H3Stream.both(it, pool, config, watch, abandoned) },
            { throw notOpened(it, StreamDirection.Bidirectional) },
        )

    /** Opens a stream this side only sends on, as [openStream] does. */
    suspend fun openUniStream(): H3Stream =
        connection.openUni().fold({ H3Stream.sendOnly(it, pool, config, watch) }, { throw notOpened(it, StreamDirection.Unidirectional) })

    /**
     * Runs [handler] for every stream the peer opens, and returns how the connection ended once it has and every
     * handler has returned. One stream's handler runs one step at a time; the handlers of different streams may run at
     * the same time, so state they share must be synchronized (see [QuicConnection.acceptEachStream]). [abandoned] is told of
     * each bidirectional one whose reading ends early, from its arrival on: before [handler] looks at it.
     */
    suspend fun acceptEachStream(
        abandoned: ReceiveAbandoned,
        handler: suspend (H3Stream) -> Unit,
    ): QuicConnectionEnd =
        coroutineScope {
            // Both kinds the peer opens, each in its own accept loop; a stream that arrived in 0-RTT is read at once (an early
            // request's HEADERS say whether it may run before the handshake is confirmed, RFC 8470 section 3), and its handle
            // stays with the stream for the handler that must wait for the handshake.
            launch { val _ = connection.eachUniArrival { arrival -> handler(H3Stream.arrivedUni(arrival, pool, config, watch)) } }
            // The end of each accept loop is the connection's, which awaitQuicEnd answers below.
            val _ =
                connection.eachArrival { arrival ->
                    val stream = H3Stream.arrived(arrival, pool, config, watch, abandoned)
                    try {
                        handler(stream)
                    } finally {
                        stream.readingOver()
                    }
                }
            connection.awaitQuicEnd()
        }

    /** Suspends until the connection has ended, and returns how. */
    suspend fun awaitEnd(): QuicConnectionEnd = connection.awaitQuicEnd()

    /** Closes the connection at once with the HTTP/3 [errorCode] as its application error. */
    suspend fun closeWithError(errorCode: Long) {
        connection.abort(QuicAppErrorCode(errorCode))
    }

    /** The failure a stream that could not be opened raises, told to the observer first. */
    internal suspend fun notOpened(
        why: StreamNotOpened,
        direction: StreamDirection,
    ): Http3TransportException {
        openFailed(why, direction)
        return Http3TransportException(
            when (why) {
                is StreamNotOpened.ConnectionEnded -> Http3TransportFailure.Gone.ConnectionEnded(connection.awaitQuicEnd())
                StreamNotOpened.DeadlinePassed -> Http3TransportFailure.NotNow.OpenDeadlinePassed
                is StreamNotOpened.Intercepted -> neverIntercepted()
            },
        )
    }

    /** Tells the observer that a [direction] stream could not be opened, for [why]. */
    internal fun openFailed(
        why: StreamNotOpened,
        direction: StreamDirection,
    ) = watch.tell { StreamOpenFailed(it, direction, why) }
}

/** An open on [QuicLink.connection], which has no interceptor around it, was answered by one: it cannot be. */
internal fun neverIntercepted(): Nothing = throw IllegalStateException("HTTP/3's own stream opens run under no interceptor")

/** Told each time QUIC took what a stream sent. The stream itself tells it, so no sender can forget to. */
internal fun interface SendsWatch {
    fun requestMoved()

    companion object {
        val None = SendsWatch { }
    }
}

/** Told once a request has the stream it asked for, before any of its head is written: from here the peer is what it waits for. */
internal fun interface StreamGiven {
    fun streamGiven()

    companion object {
        val Untold = StreamGiven { }
    }
}

/**
 * One QUIC stream as HTTP/3 reads and writes it, either direction of which may be absent. HTTP/3's frame and instruction
 * readers [receiveNext] and [readNextKeeping] the stream's own bytes in place; a [send] encodes its value straight into
 * QUIC's send queue. A read or send that does not complete raises [Http3TransportException]; every end of the receiving
 * direction, a reset with the peer's code, is answered as the [ScopedRead.NoData] the stream gave.
 *
 * Each direction is left once: by its end, a finish, a reset or a stop, whichever comes first. Leaving it again is a
 * no-op, so [close] after [reset], or [reset] after the peer's FIN, tells QUIC nothing twice.
 */
@OptIn(InternalIoApi::class)
internal class H3Stream private constructor(
    val streamId: QuicStreamId,
    private val sending: Sending,
    private val receiving: Receiving,
    private val buffers: BufferFactory,
    private val config: TransportConfig,
    internal val watch: HttpWatch,
    /** Whether the stream arrived in 0-RTT data, and the handle that waits for the handshake if so. */
    val origin: H3Origin,
    // Known as the stream is made, so no end of its reading can come before it.
    private val receiveAbandoned: ReceiveAbandoned,
) : Resettable,
    SectionStream {
    /** How long a write waits that no caller gave a bound of its own. Whoever sends names it: a bound that was given is never dropped for it unseen. */
    val writePolicy: Deadline get() = config.writePolicy

    /** [wait] as a send takes it. A wait as long as the connection's own is that policy itself, so nothing is made for it. */
    fun waiting(wait: Duration): Deadline =
        when {
            wait == writePolicy.toDuration() -> writePolicy
            wait.isInfinite() -> Deadline.UntilClosed
            else -> Deadline.Within(wait)
        }

    /** The clock of the connection's config. */
    @com.ditchoom.sansio.ExperimentalSansIoApi
    internal val clock: com.ditchoom.sansio.Clock get() = config.clock

    /** When the wait of the read that brought the last field section is over: the section may need the peer's encoder stream, and waits no longer. */
    var sectionWait = WaitEnd.Never
        private set
    private val sendSide = AtomicInt(OPEN)
    private val receiveSide = AtomicInt(OPEN)
    private val handedOver = AtomicInt(OPEN)

    // The slot this stream's request holds in its connection's [RequestsInFlight], or none: set once when the request starts, freed once.
    private val flightSlot = AtomicInt(NO_FLIGHT)
    private var flights: RequestsInFlight? = null

    /**
     * This stream is a request now: it takes a slot in [flights], which a graceful end waits on. False when [flights] refuses it,
     * and the stream is not a request in flight.
     */
    fun joinFlight(flights: RequestsInFlight): Boolean {
        val slot = flights.enter(this)
        if (slot == RequestsInFlight.REFUSED) return false
        this.flights = flights
        flightSlot.store(slot)
        return true
    }

    /**
     * Schedules this stream's sends as [priority] says, for a stream that sends: the response of a request on a server, the
     * request of one on a client. A receive-only stream has nothing to schedule.
     */
    fun reprioritize(priority: StreamPriority) {
        when (sending) {
            is Sending.To -> sending.stream.reprioritize(priority)
            Sending.Absent -> Unit
        }
    }

    /** The request on this stream has its Priority header read as [header]: see [RequestsInFlight.settle]. */
    fun settlePriority(header: StreamPriority) {
        val slot = flightSlot.load()
        if (slot != NO_FLIGHT) flights?.settle(slot, header) else reprioritize(header)
    }

    /** The request has started to reach the peer: ended now, it is [RequestUnfinished.SentNoAck]. */
    fun flightSent() {
        val slot = flightSlot.load()
        if (slot != NO_FLIGHT) flights?.markSent(slot)
    }

    /**
     * The request this side sent on the stream is over, however it ended: a direction that has not ended is ended here, ours by a reset and
     * the server's by a stop, each with [errorCode] because of [why], and the slot is free. The one way a client's request leaves flight.
     * Never suspends; once only.
     */
    fun endRequest(
        errorCode: Long,
        why: ResetWhy,
    ) {
        try {
            resetSending(errorCode, why)
            stopReading(errorCode, why)
        } catch (_: Exception) {
            // The connection is gone, and the stream with it.
        } finally {
            freeSlot()
            carried.streamOver(streamId.toHttp3StreamId())
        }
    }

    @Volatile
    private var carried: SectionsEncoder = SectionsEncoder.None

    override fun carries(encoder: SectionsEncoder) {
        if (encoder !== SectionsEncoder.None) carried = encoder
    }

    override suspend fun sendSection(
        section: SectionToSend,
        end: SendEnd,
    ) = Http3StreamWriter.writeSection(this, section, end)

    /** The sending direction is over with sections that may still be in the stream's queue: their encoder is told if QUIC never had a byte. */
    private fun sectionsMayBeUnsent() {
        val encoder = carried
        if (encoder === SectionsEncoder.None) return
        when (sending) {
            is Sending.To -> sending.stream.seam.whenNothingWent { encoder.neverReached(streamId.toHttp3StreamId()) }
            Sending.Absent -> Unit
        }
    }

    /** What the peer's QPACK encoder is told of this stream's field sections. */
    val sections = StreamSections(streamId.toHttp3StreamId())

    /** The server no longer counts the request, and its stream goes on: QUIC ends what is left of it when its handler returns. */
    fun leaveFlightToHandler() = freeSlot()

    private fun freeSlot() {
        val slot = flightSlot.exchange(NO_FLIGHT)
        if (slot != NO_FLIGHT) flights?.leave(slot)
    }

    /**
     * Gives the core stream to the WebTransport layer once HTTP/3's reader has given back the bytes after the header it
     * read: the stream keeps them and shows them to the next reader as they were lent, so nothing is copied. HTTP/3 leaves
     * both directions alone from here: [close] and [reset] tell the peer nothing. A second hand-over is refused.
     */
    fun handOver(): StreamHandOver {
        if (!handedOver.compareAndSet(OPEN, LEFT)) return StreamHandOver.AlreadyHandedOver
        sendSide.store(LEFT)
        receiveSide.store(LEFT)
        return StreamHandOver.Handed(rawStream())
    }

    private fun rawStream(): RawStream =
        when (sending) {
            is Sending.To ->
                when (receiving) {
                    is Receiving.From -> RawStream.Both(sending.stream, receiving.stream)
                    Receiving.Absent -> RawStream.SendOnly(sending.stream)
                }
            Sending.Absent ->
                when (receiving) {
                    is Receiving.From -> RawStream.ReceiveOnly(receiving.stream)
                    Receiving.Absent -> error("a stream has a direction") // unreachable: no factory makes one without
                }
        }

    /**
     * [QuicReceiveStream.receiveNext] until [until], made inside [reading]: the value [decoder] made of the next frame,
     * held until [receiveDone], or the [ScopedRead.NoData] that says why there is none. A stream with no receiving
     * direction is finished.
     */
    suspend fun <T> receiveNext(
        decoder: Decoder<T>,
        framing: FrameDetector,
        maxFrameBytes: ByteCount,
        until: WaitEnd,
    ): NextFrame<T> =
        when (receiving) {
            is Receiving.From -> receiving.stream.seam.receiveNext(decoder, framing, maxFrameBytes, until)
            Receiving.Absent -> ScopedRead.End.PeerFinished
        }

    /** The frame [receiveNext] answered is read; the stream keeps the bytes after it. */
    fun receiveDone() {
        when (receiving) {
            is Receiving.From -> receiving.stream.seam.receiveDone()
            Receiving.Absent -> Unit
        }
    }

    /**
     * [QuicReceiveStream.readNextKeeping] until [until], made inside [reading]: the stream's next bytes once it has [atLeast] of them in one
     * piece, held until [readKept], or the [ScopedRead.NoData] that says why there are none.
     */
    suspend fun readNextKeeping(
        atLeast: ReadAtLeast,
        until: WaitEnd,
    ): Any =
        when (receiving) {
            is Receiving.From -> receiving.stream.seam.readNextKeeping(until, atLeast)
            Receiving.Absent -> ScopedRead.End.PeerFinished
        }

    /** Gives back [bytes] [readNextKeeping] lent; what is left after their position is the start of the next read. */
    fun readKept(bytes: ReadBuffer) {
        when (receiving) {
            is Receiving.From -> receiving.stream.seam.readKept(bytes)
            Receiving.Absent -> Unit
        }
    }

    /** The failure a read that waited [deadline] for no bytes raises. */
    fun readDeadlinePassed(deadline: Duration): Http3TransportException =
        Http3TransportException(Http3TransportFailure.NotNow.ReadDeadlinePassed(streamId.toHttp3StreamId(), deadline))

    /** A buffer of [size] bytes from the connection's memory, owned by the reader that asked. */
    fun allocate(size: Int): PlatformBuffer = buffers.allocate(size.bytes)

    /**
     * Makes [read], a [receiveNext] or [readNextKeeping] of this stream, with QUIC's refusals raised as HTTP/3's transport
     * failures. A read's ends leave the receiving direction, all but the connection's, which leaves the whole stream.
     * Inline, so a read made through it costs its caller nothing more.
     */
    inline fun <A : Any> reading(read: () -> A): A {
        val got =
            try {
                read()
            } catch (stopped: QuicStreamClosedException) {
                throw readingStopped()
            } catch (refused: QuicStreamReadException) {
                throw readRefused(refused)
            }
        readMet(got)
        return got
    }

    /** The failure a read after this side stopped reading raises. */
    fun readingStopped(): Http3TransportException =
        Http3TransportException(Http3TransportFailure.Gone.ReadingStopped(streamId.toHttp3StreamId()))

    /** The failure a read QUIC [refused] raises. */
    fun readRefused(refused: QuicStreamReadException): Http3TransportException =
        Http3TransportException(Http3TransportFailure.ReadRefused(streamId.toHttp3StreamId(), refused.error))

    /**
     * A read answered [got]: an end other than the connection's leaves the receiving direction. An end that leaves bytes kept
     * ([ScopedRead.EndedShort]) does not: they and what they hold are still to be read, or to be let go by a stop.
     */
    fun readMet(got: Any) {
        when (got) {
            ScopedRead.End.PeerFinished, is ScopedRead.Broken -> receiveSide.store(LEFT)
            is ScopedRead.End.PeerReset -> resetByPeer(got.code, LEFT)
            is ScopedRead.EndedShort ->
                when (val end = got.end) {
                    is ScopedRead.End.PeerReset -> resetByPeer(end.code, RESET_WITH_BYTES)
                    ScopedRead.End.PeerFinished, is ScopedRead.End.ConnectionEnded -> Unit
                }
            else -> Unit
        }
    }

    /** The peer reset the receiving direction with [code], told once; [leaves] is where that puts it. */
    private fun resetByPeer(
        code: QuicAppErrorCode,
        leaves: Int,
    ) {
        if (receiveSide.compareAndSet(OPEN, leaves)) {
            watch.tell { StreamResetByPeer(Where.Stream(it, streamId.id), code) }
            receiveAbandoned.abandoned(sections)
        } else {
            receiveSide.compareAndSet(RESET_WITH_BYTES, leaves).let { }
        }
    }

    /**
     * Begins a wait of [wait] for all that one call asks of this stream: every receive made for the call is given the end answered here, so
     * nothing that arrives meanwhile begins the wait again. Nothing else makes a [WaitEnd] of a duration for this stream. Its reads throw
     * [WaitPassed], which [naming] turns into the failure the call raises.
     */
    fun begins(wait: Duration): WaitEnd =
        when (receiving) {
            is Receiving.From -> WaitEnd.of(wait, receiving.stream.seam.clock)
            Receiving.Absent -> WaitEnd.Never
        }

    /** Whether [until] came. */
    fun isOver(until: WaitEnd): Boolean = left(until) == Duration.ZERO

    private fun left(until: WaitEnd): Duration =
        when (receiving) {
            is Receiving.From -> until.left(receiving.stream.seam.clock)
            Receiving.Absent -> Duration.INFINITE
        }

    /** A field section came with a read that waits until [until]: see [sectionWait]. */
    fun sectionWaits(until: WaitEnd) {
        sectionWait = until
    }

    /** Suspends until [until] and says so; for ever when it is [WaitEnd.Never]. */
    @OptIn(InternalIoApi::class)
    suspend fun passed(until: WaitEnd): SectionOver.WaitPassed =
        clock.within(left(until), { SectionOver.WaitPassed }) { awaitCancellation() }

    /** A field section that was read will not be decoded, and nobody told the peer's encoder: it is told, once a stream (RFC 9204 §2.2.2.2). */
    fun sectionLetGo() = receiveAbandoned.abandoned(sections)

    /** Runs [read] as one wait of [wait], which it is given the end of: the failure of a wait that passed names [wait]. */
    inline fun <T> waiting(
        wait: () -> Duration,
        read: (WaitEnd) -> T,
    ): T = naming(wait) { read(begins(wait())) }

    /** Runs [read], made for a call that began a wait of [wait] with [begins]: the failure of a wait that passed names [wait]. */
    inline fun <T> naming(
        wait: () -> Duration,
        read: () -> T,
    ): T =
        try {
            read()
        } catch (passed: WaitPassed) {
            throw readDeadlinePassed(wait())
        }

    /**
     * Reads and drops the stream's bytes, none copied, until the peer finishes or resets it, or for [IgnoredInput.MOST] of them: a stream of a
     * type this side does not know may be read no further then (RFC 9114 §6.2, §9), and the peer is told. **No deadline**: such a stream is
     * idle by design, and the connection's idle timeout is its liveness.
     */
    @OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
    suspend fun discardToEnd(): Discarded {
        val discarded = IgnoredInput(clock)
        var left = IgnoredInput.MOST
        while (left > 0) {
            if (discarded.next() == BeforeReading.OthersTurn) yield()
            when (val got = reading { readNextKeeping(ReadAtLeast.Any, WaitEnd.Never) }) {
                is ReadBuffer -> {
                    left -= got.remaining()
                    discarded.discard(got.remaining())
                    got.position(got.limit())
                    readKept(got)
                }
                is ScopedRead.End.ConnectionEnded ->
                    throw Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(got.end))
                else -> return Discarded.ToItsEnd
            }
        }
        stopReading(Http3ErrorCode.STREAM_CREATION_ERROR, ResetWhy.LeftUnread)
        return Discarded.TooLong
    }

    /**
     * Encodes [value] with [encoder] straight into QUIC's send queue, all of it or none, waiting for room as [policy]
     * allows; [value] is read in place and never moved. With [SendEnd.Finish] our FIN leaves with its last bytes
     * and the direction is left. A send QUIC refuses raises [Http3TransportException].
     */
    suspend fun <T> send(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
        policy: Deadline,
    ) {
        when (end) {
            SendEnd.More -> written(sender().seam.writeValue(value, encoder, end, policy))
            SendEnd.Finish -> {
                sendSide.store(LEFT)
                val outcome =
                    try {
                        // Asked for here, and kept in no local: each one is a word of the frame every send makes.
                        sender().seam.writeValue(value, encoder, end, policy)
                    } catch (t: Throwable) {
                        // Cancelled as it waited: whether a FIN will leave is not known, so whoever gives the stream up resets it.
                        sendSide.compareAndSet(LEFT, OPEN).let { }
                        throw t
                    }
                when (outcome) {
                    // None ends the direction for sure: no FIN left, so it is still to be ended, as a refused finish leaves it.
                    is NotNow, is NeverThis, is Gone.DeadlinePassed -> sendSide.store(OPEN)
                    StreamWrite.Written, is Gone -> Unit
                }
                written(outcome)
            }
        }
    }

    /** [send] of a value QUIC's queue has room for now: whether it went. One that did not, for whatever reason, is [send]'s to wait for or to raise. */
    fun <T> sentAtOnce(
        value: T,
        encoder: Encoder<T>,
    ): Boolean = sender().seam.tryWriteValue(value, encoder, SendEnd.More) === StreamSend.Queued

    /**
     * Finishes this direction: the peer reads everything sent, then the end. A finish the peer refused is moot. One whose bound passed is not:
     * QUIC reset the direction with what still waited, and that is raised.
     */
    suspend fun finish() {
        when (sending) {
            is Sending.To ->
                if (sendSide.compareAndSet(OPEN, LEFT)) {
                    val outcome =
                        try {
                            sending.stream.seam.writeEnd(writePolicy)
                        } catch (t: Throwable) {
                            // Cancelled as it waited: whether the FIN left is not known, so whoever gives the stream up resets it, as for a write.
                            sendSide.compareAndSet(LEFT, OPEN).let { }
                            throw t
                        }
                    finished(outcome)
                }
            Sending.Absent -> Unit
        }
    }

    // A FIN another sender's write refused is not sent: the direction stays open and the refusal is loud, never dropped.
    private fun finished(outcome: StreamWrite) {
        when (outcome) {
            NotNow.SenderBusy -> {
                sendSide.store(OPEN)
                throw Http3TransportException(Http3TransportFailure.NotNow.SenderBusy(streamId.toHttp3StreamId()))
            }
            is Gone.DeadlinePassed -> written(outcome)
            StreamWrite.Written, Gone.Finished, is Gone.PeerStopped,
            is Gone.ConnectionEnded, is NeverThis.TooLarge,
            -> Unit
        }
    }

    /** Finishes the sending direction and stops a receiving one not read to its end with `H3_NO_ERROR`. */
    suspend fun close() {
        try {
            finish()
        } finally {
            stopReading(Http3ErrorCode.NO_ERROR, ResetWhy.LeftUnread)
        }
    }

    /** Resets the sending direction and stops the receiving one, each with [errorCode], when not already left: the caller gave up. */
    override suspend fun reset(errorCode: Long) = reset(errorCode, ResetWhy.Cancelled)

    /** Resets the sending direction and stops the receiving one, each with [errorCode], when not already left, because of [why]. */
    suspend fun reset(
        errorCode: Long,
        why: ResetWhy,
    ) {
        val code = QuicAppErrorCode(errorCode)
        when (sending) {
            is Sending.To ->
                if (sendSide.compareAndSet(OPEN, LEFT)) {
                    sending.stream.reset(code)
                    sectionsMayBeUnsent()
                    watch.tell { StreamResetByUs(Where.Stream(it, streamId.id), code, why) }
                }
            Sending.Absent -> Unit
        }
        stopReading(errorCode, why)
    }

    /**
     * Resets only the sending direction with [errorCode] (RESET_STREAM), when it is not already left, because of [why]: what the peer
     * answers on the other direction is still read. The request's content stops, and the peer never reads it as complete.
     */
    fun resetSending(
        errorCode: Long,
        why: ResetWhy,
    ) {
        val code = QuicAppErrorCode(errorCode)
        when (sending) {
            is Sending.To ->
                if (sendSide.compareAndSet(OPEN, LEFT)) {
                    sending.stream.reset(code)
                    sectionsMayBeUnsent()
                    watch.tell { StreamResetByUs(Where.Stream(it, streamId.id), code, why) }
                }
            Sending.Absent -> Unit
        }
    }

    /**
     * Whether [failure] is the peer's stop of this stream's sending direction, whatever its code. It ends what this side sends and says
     * nothing of the other direction: what became of the exchange is what the peer sends there, a whole answer (RFC 9114 §4.1) or a reset.
     */
    fun isStopByPeer(failure: Throwable): Boolean =
        failure is Http3TransportException && failure.failure is Http3TransportFailure.Gone.PeerStopped && sendSide.load() == GONE

    /**
     * This stream's handler is over, and QUIC stops what it did not read. A field section among that, trailers whose content did not end
     * in time say, will not be decoded, which the peer's QPACK encoder is told (RFC 9204 §2.2.2.2).
     */
    fun readingOver() {
        when (receiving) {
            is Receiving.From -> if (receiveSide.compareAndSet(OPEN, LEFT)) receiveAbandoned.abandoned(sections)
            Receiving.Absent -> Unit
        }
    }

    private fun stopReading(
        errorCode: Long,
        why: ResetWhy,
    ) {
        when (receiving) {
            is Receiving.From ->
                if (receiveSide.compareAndSet(OPEN, LEFT)) {
                    receiving.stream.stop(QuicAppErrorCode(errorCode))
                    watch.tell { StreamStoppedByUs(Where.Stream(it, streamId.id), QuicAppErrorCode(errorCode), why) }
                    receiveAbandoned.abandoned(sections)
                } else if (receiveSide.compareAndSet(RESET_WITH_BYTES, LEFT)) {
                    // The reset was told when it was met: this lets go of what the stream still keeps.
                    receiving.stream.stop(QuicAppErrorCode(errorCode))
                }
            Receiving.Absent -> Unit
        }
    }

    private fun sender(): QuicSendStream =
        when (sending) {
            is Sending.To -> sending.stream
            Sending.Absent -> throw UnsupportedOperationException("stream ${streamId.id} has no sending direction")
        }

    private var sends: SendsWatch = SendsWatch.None

    /** [watch] hears of every send of this stream from now on. Its one sender's, before it sends. */
    fun watchSends(watch: SendsWatch) {
        sends = watch
    }

    private fun written(outcome: StreamWrite) {
        when (outcome) {
            StreamWrite.Written -> sends.requestMoved()
            // The seam's contract throws for a send after this side ended the direction, as the 4.x seam did.
            Gone.Finished -> throw QuicStreamClosedException(streamId.id, QuicStreamSide.Write)
            // Two writes at once on one stream are this module's own bug: thrown as the read side's ReadRefused is.
            NotNow.SenderBusy ->
                throw Http3TransportException(Http3TransportFailure.NotNow.SenderBusy(streamId.toHttp3StreamId()))
            is NeverThis.TooLarge ->
                throw Http3TransportException(
                    Http3TransportFailure.NeverThis.TooLarge(streamId.toHttp3StreamId(), outcome.neededBytes, outcome.maxBytes),
                )
            is Gone.PeerStopped -> {
                if (sendSide.exchange(GONE) != GONE) watch.tell { StreamStoppedByPeer(Where.Stream(it, streamId.id), outcome.code) }
                sectionsMayBeUnsent()
                throw Http3TransportException(Http3TransportFailure.Gone.PeerStopped(streamId.toHttp3StreamId(), outcome.code))
            }
            is Gone.ConnectionEnded ->
                throw Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(outcome.end))
            is Gone.DeadlinePassed -> {
                // After a finish QUIC reset the direction, with what waited in its queue; a stream that goes on tells nothing.
                sectionsMayBeUnsent()
                throw Http3TransportException(
                    Http3TransportFailure.Gone.WriteDeadlinePassed(streamId.toHttp3StreamId(), outcome.bytesTaken),
                )
            }
        }
    }

    private sealed interface Sending {
        class To(
            val stream: QuicSendStream,
        ) : Sending

        data object Absent : Sending
    }

    private sealed interface Receiving {
        class From(
            val stream: QuicReceiveStream,
        ) : Receiving

        data object Absent : Receiving
    }

    companion object {
        private const val NO_FLIGHT = -2
        private const val OPEN = 0
        private const val LEFT = 1

        // The peer stopped the sending direction and it was told: a direction the peer stopped is also left.
        private const val GONE = 2

        // The peer reset the receiving direction, which was told, and the stream keeps bytes from before the reset.
        private const val RESET_WITH_BYTES = 3

        fun both(
            stream: QuicStream,
            buffers: BufferFactory,
            config: TransportConfig,
            watch: HttpWatch = HttpWatch.Off,
            abandoned: ReceiveAbandoned = ReceiveAbandoned.Nobody,
        ): H3Stream =
            H3Stream(
                stream.id,
                Sending.To(stream.send),
                Receiving.From(stream.receive),
                buffers,
                config,
                watch,
                H3Origin.Confirmed,
                abandoned,
            )

        fun sendOnly(
            stream: QuicSendStream,
            buffers: BufferFactory,
            config: TransportConfig,
            watch: HttpWatch = HttpWatch.Off,
        ): H3Stream =
            H3Stream(
                stream.id,
                Sending.To(stream),
                Receiving.Absent,
                buffers,
                config,
                watch,
                H3Origin.Confirmed,
                ReceiveAbandoned.Nobody,
            )

        /**
         * A bidirectional stream the peer opened. One that arrived in 0-RTT is read at once, its replay accepted as HTTP/3 reads the
         * HEADERS of an early request before it decides whether the request may run (RFC 8470 section 3); [origin] keeps the
         * handle for the handler that must wait for the handshake.
         */
        fun arrived(
            arrival: Arrival<QuicStream>,
            buffers: BufferFactory,
            config: TransportConfig,
            watch: HttpWatch,
            abandoned: ReceiveAbandoned,
        ): H3Stream =
            when (arrival) {
                is Arrival.Confirmed -> both(arrival.stream, buffers, config, watch, abandoned)
                is Arrival.Early -> {
                    val stream = arrival.acceptReplay(ReplaySafe.Idempotent)
                    H3Stream(
                        stream.id,
                        Sending.To(stream.send),
                        Receiving.From(stream.receive),
                        buffers,
                        config,
                        watch,
                        H3Origin.Early(arrival),
                        abandoned,
                    )
                }
            }

        /** As [arrived], for a stream the peer opened that only it sends on. */
        fun arrivedUni(
            arrival: Arrival<QuicReceiveStream>,
            buffers: BufferFactory,
            config: TransportConfig,
            watch: HttpWatch = HttpWatch.Off,
        ): H3Stream =
            when (arrival) {
                is Arrival.Confirmed -> receiveOnly(arrival.stream, buffers, config, watch, H3Origin.Confirmed)
                is Arrival.Early ->
                    receiveOnly(
                        arrival.acceptReplay(ReplaySafe.Idempotent),
                        buffers,
                        config,
                        watch,
                        H3Origin.Early(arrival),
                    )
            }

        private fun receiveOnly(
            stream: QuicReceiveStream,
            buffers: BufferFactory,
            config: TransportConfig,
            watch: HttpWatch,
            origin: H3Origin,
        ): H3Stream =
            H3Stream(
                stream.id,
                Sending.Absent,
                Receiving.From(stream),
                buffers,
                config,
                watch,
                origin,
                ReceiveAbandoned.Nobody,
            )
    }
}

/** The bidirectional streams the peer opens as they arrive: early ones only on the connection of a server that accepts 0-RTT. */
private suspend fun QuicConnection.eachArrival(each: suspend (Arrival<QuicStream>) -> Unit): End =
    if (this is EarlyQuicConnection) acceptEachEarly(each) else acceptEach { each(Arrival.Confirmed(it)) }

/** As [eachArrival], for the streams only the peer sends on. */
private suspend fun QuicConnection.eachUniArrival(each: suspend (Arrival<QuicReceiveStream>) -> Unit): End =
    if (this is EarlyQuicConnection) acceptUniEachEarly(each) else acceptUniEach { each(Arrival.Confirmed(it)) }

/** How [H3Stream.discardToEnd] left a stream. */
internal enum class Discarded {
    /** The peer ended it. */
    ToItsEnd,

    /** It went on and on: this side stopped it. */
    TooLong,
}

/** Whether a stream the peer opened arrived in 0-RTT data, which an attacker can replay (RFC 9001 section 4.1.1). */
internal sealed interface H3Origin {
    /** The stream arrived after the handshake, or this side opened it: nothing on it is a replay. */
    data object Confirmed : H3Origin

    /** The stream arrived early; [handle] waits for the handshake. */
    class Early(
        val handle: Arrival.Early<*>,
    ) : H3Origin
}

@OptIn(InternalIoApi::class)
private fun poolOver(factory: BufferFactory): BufferPool =
    when (factory) {
        is BufferPool -> factory
        is PoolBackedMemory -> factory.pool
        else -> BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = factory)
    }

/**
 * This config for the QUIC connection under HTTP/3, whose streams get no limit of the app's: HTTP/3 waits on the reads of control and QPACK
 * streams for as long as the connection lives, and applies the app's policies to the requests itself.
 */
internal fun TransportConfig.underHttp3(): TransportConfig = withReadPolicy(Deadline.UntilClosed).withWritePolicy(Deadline.UntilClosed)
