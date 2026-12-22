@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.writeFully
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicUnreadAtClose
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.UdpSocketChannelFactory
import com.ditchoom.quic.quiche.core.conn.ClientTokens
import com.ditchoom.quic.quiche.core.conn.FlightSize
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.loop.Loops
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** The idle timeout of [coreTestOptions]. */
internal val CORE_TEST_IDLE = 10.seconds

/** The options every core test connects with. */
internal val coreTestOptions =
    QuicOptions.Default
        .withApplicationProtocols(listOf(ApplicationProtocol("test")))
        .withPeerVerification(PeerVerification.Skipped)
        .withIdleTimeout((IdleTimeout.After.of(CORE_TEST_IDLE) as IdleTimeout.After.Made.Ok).timeout)

/**
 * The bound of a wait that is no part of what a test asserts: past what any host needs, so none is judged by its speed, and still a bound,
 * so the code under test arms what it arms in production. A run that hangs is the build's to end, with its stacks.
 */
internal val UNHURRIED = 1.hours

/**
 * These options for a test whose connections may sit idle for as long as the host takes over its work. A connection's idle timeout is the
 * smaller of its two ends' (RFC 9000 section 10.1): give it to the server and to the client.
 */
internal fun QuicOptions.unhurried(): QuicOptions = withIdleTimeout((IdleTimeout.After.of(UNHURRIED) as IdleTimeout.After.Made.Ok).timeout)

/** [coreTestOptions] for a client whose server opens streams to it: a client refuses them by default. */
internal val acceptingClientOptions = coreTestOptions.withIncomingStreams(IncomingStreams.Accept())

/**
 * The client's own word that its connection ended, for a test that must act once a peer's close was received rather
 * than after a delay: [tracing] records the connection onto a sink that completes [ended] at its Closed phase, which the
 * connection publishes only after its end is set. One per connection.
 */
internal class EndSeen {
    val ended = CompletableDeferred<Unit>()

    val tracing: Tracing =
        Tracing.Captured(
            QuicTraceCapture.sharing(TraceSink { event -> if (event is TraceEvent.State && event.name == CLOSED) ended.complete(Unit) }),
        )

    private companion object {
        val CLOSED = ConnectionPhase.Closed::class.qualifiedName
    }
}

/** The prefix of the loop threads' names, as [coreConnect] starts them. */
internal const val LOOP_THREAD = "quic-core-client"

internal suspend fun connectCore(
    port: Int,
    host: String = "127.0.0.1",
    identity: Host = Host("localhost"),
    loops: Loops = Loops.Shared,
    factory: BufferFactory = leakedMemory(),
    api: com.ditchoom.quic.quiche.QuicheApi = platformQuicheApi(),
    options: QuicOptions = coreTestOptions,
    tokens: ClientTokens = ClientTokens.NotKept,
    timeout: Duration = 10.seconds,
    clocks: Clocks = Clocks.System,
    routeSource: suspend (UdpSocketChannelFactory) -> RouteSource = { it.routeSourceAddress() },
    handlers: HandlerChoice = HandlerChoice.Auto,
    maxFrameBytes: ByteCount = DEFAULT_MAX_FRAME_BYTES,
    wrapIo: (DatagramBatchIo) -> DatagramBatchIo = { it },
): CoreClient =
    coreConnect(
        mismatch = MismatchResponse.Fail,
        host = host,
        port = port,
        identity = identity,
        // A test's own store stays; the process's default would offer another test's ticket on a reused port.
        options = if (options.sessionStore === QuicSessionStore.Default) options.withSessionStore(QuicSessionStore.NotKept) else options,
        factory = factory,
        api = api,
        deadline = ConnectDeadline.after(timeout, clocks),
        readPolicy = Deadline.Within(10.seconds),
        writePolicy = Deadline.Within(10.seconds),
        wrapIo = wrapIo,
        loops = loops,
        flight = TEST_FLIGHT,
        tokens = tokens,
        routeSource = routeSource,
        handlers = handlers,
        maxFrameBytes = maxFrameBytes,
    )

/** The flight recording of a test's client connection: a server connection's size. */
internal val TEST_FLIGHT = FlightSize(records = 256)

/** Writes [payload] on [stream] while reading the echo; returns what came back. */
internal suspend fun echoOver(
    stream: QuicByteStream,
    payload: ByteArray,
): ByteArray {
    val received = ReceivedBytes(payload.size)
    coroutineScope {
        // `connection-3-reader` beside its writer `connection-3`, so a dump joins the two.
        val reader =
            async(CoroutineName("${coroutineContext[CoroutineName]?.name ?: "echo"}-reader")) {
                while (received.size < payload.size) {
                    if (stream.read(10.seconds) { received.add(it) } !is ScopedReadResult.Data<*>) break
                }
            }
        stream.writeFullyFreeing(
            BufferPool.io.allocate(payload.size.bytes).apply {
                writeBytes(payload)
                resetForRead()
            },
            10.seconds,
        )
        reader.await()
    }
    return received.toByteArray()
}

/** What a reader collected, in order. */
internal class ReceivedBytes(
    expected: Int,
) {
    private var bytes = ByteArray(maxOf(expected, 16))

    var size = 0
        private set

    fun add(buffer: ReadBuffer) {
        val n = buffer.remaining()
        if (size + n > bytes.size) bytes = bytes.copyOf(maxOf(bytes.size * 2, size + n))
        buffer.readByteArray(n).copyInto(bytes, size)
        size += n
    }

    fun toByteArray(): ByteArray = bytes.copyOf(size)
}

internal suspend fun <T> onIo(block: suspend CoroutineScope.() -> T): T = withContext(Dispatchers.IO, block)

/**
 * Runs [block] on this connection for no longer than it lives. When the connection ends first, [block] is cancelled once
 * nothing the connection received is left to read (or after [linger]) and this throws a [QuicCloseException] with the
 * close's reason; what [block] returns or throws itself wins, and so does the caller's own cancellation. An end this
 * side asked for with an application error is not the connection dying: [block] unwinds on its own.
 */
internal suspend fun <R> CoreConnection.runUntilEnded(
    linger: Duration,
    block: suspend CoreConnection.() -> R,
): R {
    val diedFirst = CompletableDeferred<QuicCloseException>()
    val returned = CompletableDeferred<R>()
    return try {
        coroutineScope {
            val body = async(start = CoroutineStart.UNDISPATCHED) { block().also { returned.complete(it) } }
            val watch =
                launch {
                    val closed = state.filterIsInstance<ConnectionPhase.Closed>().first()
                    val end = closed.end
                    if (end is QuicConnectionEnd.ByASide.ByLocal && end.error is QuicError.ApplicationError) return@launch
                    withTimeoutOrNull(linger) { unreadAtClose.filterIsInstance<QuicUnreadAtClose.AllRead>().first() }
                    val close = closeOf(edge.closed.await().end, QuicCloseCircumstance.Ended)
                    diedFirst.complete(close)
                    body.cancel(CancellationException("connection closed", close))
                }
            try {
                body.await()
            } finally {
                watch.cancel()
            }
        }
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (returned.isCompleted) return returned.await()
        if (diedFirst.isCompleted) throw diedFirst.await()
        throw e
    }
}

/** The refusal [connect] failed with: its connection ended as a server whose certificate the client's check refused. */
internal suspend inline fun refusedBy(crossinline connect: suspend () -> Any?): TrustFailure =
    kotlin.test
        .assertIs<QuicConnectionEnd.Refused.ServerCertificate>(
            kotlin.test.assertFailsWith<QuicCloseException> { connect() }.end,
            "the check's refusal, with its reason",
        ).refusal

/** [writeFully] of a pooled buffer the caller owns: the write copies, so the buffer goes back to its pool afterwards. */
suspend fun com.ditchoom.io.ByteSink.writeFullyFreeing(
    buffer: ReadBuffer,
    deadline: kotlin.time.Duration,
): com.ditchoom.outcome.Outcome<com.ditchoom.io.BytesWritten> =
    try {
        writeFully(buffer, deadline)
    } finally {
        buffer.freeIfNeeded()
    }
