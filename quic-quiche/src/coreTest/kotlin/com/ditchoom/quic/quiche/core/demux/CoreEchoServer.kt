package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.writeFully
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.edge.CoreConnection
import com.ditchoom.quic.quiche.core.edge.CoreServer
import com.ditchoom.quic.quiche.core.edge.closeWhenServed
import com.ditchoom.quic.quiche.core.edge.coreServe
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.eachConnection
import com.ditchoom.quic.quiche.core.edge.eachStream
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.sched.sendRuleOfThisRuntime
import com.ditchoom.quic.quiche.core.testing.RigClock
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.time.Duration

/** 127.0.0.1 at [port]; port 0 lets the system choose one. */
internal fun loopbackV4(port: Int = 0): PeerKey = PeerKey.v4(port, LOOPBACK_V4)

/** The IPv4 wildcard at [port]: a server bound to it listens on both families. */
internal fun wildcardV4(port: Int = 0): PeerKey = PeerKey.v4(port, 0L)

/**
 * Serves on a loopback port with [config], echoing every stream of every connection, for the length of [body]; the server
 * is closed afterwards. Each of the server's reads and writes is bounded by [opBound]. [body] gets the server.
 */
internal suspend fun withCoreEchoServer(
    clock: RigClock,
    config: ServerConfig = ServerConfig(clocks = clock.clocks),
    opBound: Duration = ECHO_OP_BOUND,
    bind: PeerKey = loopbackV4(),
    wrapIo: (EndpointLinks) -> EndpointLinks = { it },
    api: QuicheApi = platformQuicheApi(),
    onAccepted: (CoreConnection) -> Unit = {},
    unsolicited: suspend CoreConnection.() -> Unit = {},
    factory: BufferFactory = leakedMemory(),
    options: QuicServerOptions = coreTestOptions.forServer(),
    sends: SendRule = sendRuleOfThisRuntime,
    body: suspend CoroutineScope.(CoreServer) -> Unit,
) = withCoreStreamServer(
    clock = clock,
    config = config,
    bind = bind,
    wrapIo = wrapIo,
    api = api,
    onAccepted = onAccepted,
    unsolicited = unsolicited,
    factory = factory,
    options = options,
    sends = sends,
    opBound = opBound,
    onStream = { echoStream(it, opBound) },
    body = body,
)

/**
 * Serves on a loopback port with [config], running [onStream] on every stream of every connection, for the length of
 * [body]; the server is closed afterwards. Each of the server's reads and writes is bounded by [opBound]. [unsolicited] runs on each accepted connection before its streams are handed
 * out. [body] gets the server.
 */
internal suspend fun withCoreStreamServer(
    clock: RigClock,
    config: ServerConfig = ServerConfig(clocks = clock.clocks),
    bind: PeerKey = loopbackV4(),
    wrapIo: (EndpointLinks) -> EndpointLinks = { it },
    api: QuicheApi = platformQuicheApi(),
    onAccepted: (CoreConnection) -> Unit = {},
    unsolicited: suspend CoreConnection.() -> Unit = {},
    factory: BufferFactory = leakedMemory(),
    options: QuicServerOptions = coreTestOptions.forServer(),
    sends: SendRule = sendRuleOfThisRuntime,
    opBound: Duration = ECHO_OP_BOUND,
    onStream: suspend (QuicByteStream) -> Unit,
    body: suspend CoroutineScope.(CoreServer) -> Unit,
) {
    val server =
        coreServe(
            mismatch = MismatchResponse.Fail,
            bind = bind,
            tls = platformTlsConfig(),
            options = options,
            factory = factory,
            api = api,
            readPolicy = Deadline.Within(opBound),
            writePolicy = Deadline.Within(opBound),
            config = config,
            clock = clock,
            wrapIo = wrapIo,
            sends = sends,
            stack = testNetStack,
        )
    try {
        coroutineScope {
            // The handlers only suspend: on IO every resumption could wake another of its up to 64 workers.
            val serving = launch(Dispatchers.Default) { serveStreams(server, onAccepted, unsolicited, onStream) }
            body(server)
            serving.cancel()
        }
    } finally {
        server.close()
    }
}

/** Reads [stream] and writes every buffer back, each read and write bounded by [opBound], until the peer finishes it. */
internal suspend fun echoStream(
    stream: QuicByteStream,
    opBound: Duration = ECHO_OP_BOUND,
) {
    while (stream.read(opBound) { stream.writeFully(it, opBound) } is ScopedReadResult.Data<*>) Unit
    stream.close()
}

/**
 * How long an echo server's read or write waits by default: until the peer or the server ends the stream. How long a test's client stays quiet
 * between two calls is the test's own, and a server that gives up on it leaves the next call without an answer.
 */
private val ECHO_OP_BOUND: Duration = Duration.INFINITE

/**
 * Runs [onStream] on every stream of every connection [server] accepts until the server stops or the caller cancels.
 * [unsolicited] runs on each accepted connection before its streams are collected.
 */
private suspend fun serveStreams(
    server: CoreServer,
    onAccepted: (CoreConnection) -> Unit,
    unsolicited: suspend CoreConnection.() -> Unit,
    onStream: suspend (QuicByteStream) -> Unit,
) {
    try {
        coroutineScope {
            server.eachConnection { connection ->
                onAccepted(connection)
                launch {
                    try {
                        connection.unsolicited()
                        connection.eachStream { stream ->
                            launch {
                                // The peer closing the connection ends a handler; it is not a failure of the server.
                                try {
                                    onStream(stream)
                                } catch (closed: QuicCloseException) {
                                    Unit
                                }
                            }
                        }
                    } catch (closed: QuicCloseException) {
                        Unit
                    } finally {
                        // The application owns an accepted connection: what it still holds (unread stream bytes, a pooled run) goes back when it closes.
                        connection.closeWhenServed()
                    }
                }
            }
        }
    } catch (stopped: QuicCloseException) {
        Unit
    } catch (stopped: CancellationException) {
        throw stopped
    }
}

private const val LOOPBACK_V4 = 0x7f000001L
