@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.UniStreams
import com.ditchoom.io.read
import com.ditchoom.io.testkit.contract.BidiConnection
import com.ditchoom.io.testkit.contract.BidiPair
import com.ditchoom.io.testkit.contract.EarlyBidiConnection
import com.ditchoom.io.testkit.contract.EarlyUniConnection
import com.ditchoom.io.testkit.contract.PairClose
import com.ditchoom.io.testkit.contract.ResettablePair
import com.ditchoom.io.testkit.contract.StoppablePair
import com.ditchoom.io.testkit.contract.StreamsTransportRig
import com.ditchoom.io.testkit.contract.UniConnection
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.ObservableQuicLink
import com.ditchoom.quic.QuicAccept
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.HandshakeHoldApi
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.demux.loopbackV4
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.session.QuicEarlyDataScope
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.streamTransport
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The real quiche engine behind the io stream contracts (O2): a loopback server and client, built per fixture and closed by
 * [close]. A contract asks for a fixture and runs its own checks on it, so everything here is set up before the first verb.
 *
 * The two ends of one stream are made visible to each other first, as QUIC requires: a stream does not exist at the peer
 * until a frame of it arrives, so the pairs prime the stream with one byte the accepting end reads and drops.
 */
internal class QuicStreamContractRig(
    /** What both ends' connections take their buffers from. */
    private val memory: () -> BufferFactory = ::leakedMemory,
    private val dialing: () -> TransportConfig = { TransportConfig.Default.leaked() },
) {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val closing = ArrayList<suspend () -> Unit>()

    /** The pairs' accepting handlers end first: a stream lives as long as the `each` block it was handed to. */
    private val streamsLetGo = ArrayList<suspend () -> Unit>()

    /** The dialing ends close before the serving ones: a connection its peer ended first keeps its memory until closed. */
    private val clientClosing = ArrayList<suspend () -> Unit>()

    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withSessionStore(QuicSessionStore.NotKept)
            .withIncomingStreams(
                com.ditchoom.quic.IncomingStreams
                    .Accept(),
            )

    /** Closes every fixture this rig made. */
    suspend fun close() {
        for (close in streamsLetGo + clientClosing.asReversed() + closing.asReversed()) runCatching { close() }
        scope.cancel()
        loops.close()
    }

    /** A connected client and the server's end of its connection, handshake complete. */
    private class Connected(
        val client: QuicConnection,
        val server: QuicConnection,
    )

    private suspend fun connected(connectionOptions: QuicClientOptions = options): Connected =
        connected(connectionOptions, connectionOptions.forServer())

    /** A connected pair whose server is made with [serverOptions] and whose client with [clientOptions]. */
    private suspend fun connected(
        clientOptions: QuicClientOptions,
        serverOptions: QuicServerOptions,
    ): Connected {
        val hold = HandshakeHoldApi(platformQuicheApi())
        val listener = listener(hold, serverOptions, Serves.Confirmed)
        val client = dial(listener.port.number, clientOptions)
        val server = accepted(listener)
        return Connected(client, server)
    }

    /** The next connection [listener] hands over; the test fails when none comes in time. */
    private suspend fun <C : QuicConnection> accepted(listener: CoreListener<C>): C =
        when (val next = withTimeout(WAIT) { listener.accept(Deadline.UntilClosed) }) {
            is QuicAccept.Accepted -> next.connection
            QuicAccept.DeadlinePassed, QuicAccept.StoppedAccepting -> error("no connection: $next")
        }

    private suspend fun <C : QuicConnection> listener(
        hold: HandshakeHoldApi,
        serverOptions: QuicServerOptions,
        serves: Serves<C>,
    ): CoreListener<C> {
        val listener =
            CoreListener(
                coreServe(
                    bind = loopbackV4(),
                    tls = platformTlsConfig(),
                    options = serverOptions,
                    factory = memory(),
                    api = hold,
                    readPolicy = TransportConfig.Default.readPolicy,
                    writePolicy = TransportConfig.Default.writePolicy,
                    stack = testNetStack,
                    config = ServerConfig(clocks = realClock.clocks),
                    clock = realClock,
                ),
                serves,
            )
        closing += { listener.closeAll() }
        return listener
    }

    private suspend fun dial(
        port: Int,
        clientOptions: QuicClientOptions,
    ): QuicConnection {
        val peer = candidatesDial(listOf(SocketAddress(IpAddress(LOOPBACK), Port(port))), "localhost")
        val transport = dialing()
        val connect = connectQuicOnCore(peer, clientOptions, transport, WAIT)
        val client = (connect as? QuicConnect.Connected)?.value ?: error("the client did not connect: $connect")
        told(client, transport)
        clientClosing += {
            client.close()
            client.awaitEnd()
        }
        return client
    }

    /**
     * The connect here goes below the public `connectQuic` (which tells the config's observer of the connection it made), so the
     * observer is told here, as the public connect does: without it a connection's end is never seen by an observer of its config.
     */
    private fun told(
        connection: QuicConnection,
        transport: TransportConfig,
    ) {
        when (val watch = transport.watch) {
            Watch.Off -> Unit
            is Watch.On -> (connection as ObservableQuicLink).observe(watch, LinkNames.next("quic"), transport.slowStep)
        }
    }

    // ---- one stream, both ends --------------------------------------------------------------------------------

    /** One bidirectional stream: [left] opened by the client, [right] accepted by the server, primed and clean. */
    suspend fun streamPair(): Pair<QuicStream, QuicStream> = withClient().let { it.left to it.right }

    /** Both ends of a stream, and the connection that opened it. */
    private class ClientPair(
        val left: QuicStream,
        val right: QuicStream,
        val client: QuicConnection,
    )

    private suspend fun withClient(): ClientPair = withContext(Dispatchers.Default) { streamPairOnTheClock() }

    private suspend fun streamPairOnTheClock(): ClientPair {
        val both = connected()
        val arrivals = kotlinx.coroutines.channels.Channel<QuicStream>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        // The accepted end lives as long as the `each` block that was handed it. A pair is used by the whole contract case, so its
        // block ends when the fixture is closed (and the stream with it), before either connection is closed.
        val letGo = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        val accepting =
            scope.async {
                both.server.acceptEach { stream ->
                    try {
                        arrivals.send(stream)
                        letGo.await()
                    } finally {
                        returned.complete(Unit)
                    }
                }
            }
        streamsLetGo +=
            {
                letGo.complete(Unit)
                returned.await()
            }
        closing += {
            both.server.close()
            accepting.await()
        }
        val left = both.client.open().getOrElse { throw AssertionError("no stream: $it") }
        val prime = BufferFactory.deterministic().allocate(PRIME.length.bytes)
        prime.writeText(PRIME)
        prime.resetForRead()
        left.write(prime).fold({ }, { error("priming write failed: $it") })
        val right = withTimeout(WAIT) { arrivals.receive() }
        right.read<String> { readString(PRIME.length) }.fold({ }, { error("priming read failed: $it") })
        return ClientPair(left, right, both.client)
    }

    /** [streamPair], whose [BidiPair.leftClose] closes the client's connection. */
    suspend fun bidiPair(): BidiPair {
        val pair = withClient()
        val client = pair.client
        return BidiPair(pair.left, pair.right, PairClose({ client.close() }, { client.abort(QuicAppErrorCode(0)) }))
    }

    suspend fun resettablePair(): ResettablePair<QuicAppErrorCode, QuicStream> =
        streamPair().let { (left, right) -> ResettablePair(left, right, ::QuicAppErrorCode) }

    suspend fun stoppablePair(): StoppablePair<QuicAppErrorCode, QuicStream> =
        streamPair().let { (left, right) -> StoppablePair(left, right, ::QuicAppErrorCode) }

    // ---- a transport over the streams of one connection ----------------------------------------------------------

    /** The client's transport, over the client as [through] makes it, on a server that allows one stream at a time. */
    suspend fun streamsTransport(through: (QuicConnection) -> QuicConnection = { it }): StreamsTransportRig<QuicAppErrorCode, QuicStream> =
        withContext(Dispatchers.Default) {
            val oneAtATime =
                com.ditchoom.quic.IncomingStreams
                    .Accept(bidirectional = QuicStreamLimit(1u))
            val both = connected(options, options.withIncomingStreams(oneAtATime).forServer())
            closing += { both.server.close() }
            StreamsTransportRig(through(both.client).streamTransport(), both.server, ::QuicAppErrorCode) {
                both.server.abort(QuicAppErrorCode(0))
            }
        }

    // ---- one pair of connections, datagrams negotiated -------------------------------------------------------

    /** A connected client and the server's end of its connection, both carrying RFC 9221 datagrams, handshake complete. */
    suspend fun datagramPair(): Pair<QuicConnection, QuicConnection> =
        withContext(Dispatchers.Default) {
            val both =
                connected(
                    options.withDatagrams(
                        com.ditchoom.quic.DatagramSupport
                            .Enabled(),
                    ),
                )
            closing += { both.server.close() }
            both.client to both.server
        }

    /**
     * A client whose server is configured to carry datagrams ([carryingServer]) and one whose server is not ([plainServer]); both clients
     * carry them, so the peer's transport parameters are the only difference, handshake complete.
     */
    suspend fun datagramNegotiations(): Pair<QuicConnection, QuicConnection> =
        withContext(Dispatchers.Default) {
            val carrying =
                options.withDatagrams(
                    com.ditchoom.quic.DatagramSupport
                        .Enabled(),
                )
            val plain = options.withDatagrams(com.ditchoom.quic.DatagramSupport.Disabled)
            val carryingServer = connected(carrying, carrying.forServer())
            val plainServer = connected(carrying, plain.forServer())
            closing += { carryingServer.server.close() }
            closing += { plainServer.server.close() }
            carryingServer.client to plainServer.client
        }

    // ---- one connection, before its handshake completes ---------------------------------------------------------

    /**
     * A resumed client whose first flight is held until a stream it opened is finished, and a server that accepts its 0-RTT
     * while its own handshake is held: a stream the client opens and finishes arrives [com.ditchoom.io.Arrival.Early]; after
     * [Early.completeHandshake], [com.ditchoom.io.Arrival.Confirmed].
     */
    suspend fun early(): Early = withContext(Dispatchers.Default) { earlyOnTheClock() }

    private suspend fun earlyOnTheClock(): Early {
        val hold = HandshakeHoldApi(platformQuicheApi())
        // A connection that ends before its handshake does is lost to the server, which learns it by this bound: the clients' Handshake
        // packets, a close among them, are dropped. A handshake here takes milliseconds.
        val serverOptions =
            options
                .forServer()
                .withEarlyDataRule(EarlyDataRule.Accepted)
                .withHandshakePolicy(HandshakePolicy.Bounded(HELD_HANDSHAKE_BOUND))
        val listener = listener(hold, serverOptions, Serves.Early)
        val cache = FirstTicket()
        val first = dial(listener.port.number, options.withSessionStore(QuicSessionStore.Supplied(cache)))
        val firstServer = accepted(listener)
        val ticket = withTimeout(WAIT) { cache.issued.await() }
        first.abort(QuicAppErrorCode(0))
        firstServer.abort(QuicAppErrorCode(0))

        hold.holdHandshakes()
        val flight = CompletableDeferred<Unit>()
        val scopes = CompletableDeferred<QuicEarlyDataScope>()
        val connection =
            scope.async {
                val peer = candidatesDial(listOf(SocketAddress(IpAddress(LOOPBACK), Port(listener.port.number))), "localhost")
                val resumed =
                    options.withResumption(
                        QuicResumption.ResumeWithEarlyData(ticket) {
                            scopes.complete(this)
                            flight.await()
                        },
                    )
                val transport = dialing()
                val connect = connectQuicOnCore(peer, resumed, transport, WAIT)
                ((connect as? QuicConnect.Connected)?.value ?: error("the resumed client did not connect: $connect")).also {
                    told(it, transport)
                    clientClosing += { it.abort(QuicAppErrorCode(0)) }
                }
            }
        val server =
            scope.async { accepted(listener) }
        closing += { server.await().abort(QuicAppErrorCode(0)) }
        return Early(hold, flight, scopes, connection, server)
    }

    /** The pair of ends [early] made. */
    inner class Early(
        private val hold: HandshakeHoldApi,
        private val flight: CompletableDeferred<Unit>,
        private val scopes: CompletableDeferred<QuicEarlyDataScope>,
        private val client: kotlinx.coroutines.Deferred<QuicConnection>,
        private val server: kotlinx.coroutines.Deferred<EarlyQuicConnection>,
    ) {
        /** Lets the server's handshake complete, and the first flight leave if it has not. */
        fun completeHandshake() {
            flight.complete(Unit)
            hold.release()
        }

        /** The client closes the connection. */
        fun endConnection() {
            flight.complete(Unit)
            // The verb does not suspend, and the suites open and accept right after it: the close is done when it returns.
            recordedBlocking { withContext(Dispatchers.Default) { client.await().abort(QuicAppErrorCode(0)) } }
        }

        val local: LocalEnd = LocalEnd()
        val remote: RemoteEnd = RemoteEnd(server)

        inner class LocalEnd :
            com.ditchoom.io.BidiStreams<QuicStream>,
            UniStreams<QuicSendStream, QuicReceiveStream> {
            override suspend fun open(wait: Deadline): Outcome<QuicStream, StreamNotOpened> =
                if (flight.isCompleted) {
                    client.await().open(wait)
                } else {
                    scopes.await().open(wait).fold(
                        { Outcome.ok(FlightGatedStream(it) { flight.complete(Unit) }) },
                        { Outcome.failed(it) },
                    )
                }

            override suspend fun acceptEach(each: suspend (QuicStream) -> Unit): End = client.await().acceptEach(each)

            override suspend fun openUni(wait: Deadline): Outcome<QuicSendStream, StreamNotOpened> =
                if (flight.isCompleted) {
                    client.await().openUni(wait)
                } else {
                    scopes.await().openUni(wait).fold(
                        { Outcome.ok(FlightGatedSend(it) { flight.complete(Unit) }) },
                        { Outcome.failed(it) },
                    )
                }

            override suspend fun acceptUniEach(each: suspend (QuicReceiveStream) -> Unit): End = client.await().acceptUniEach(each)
        }
    }

    fun bidiConnection(early: Early): BidiConnection<QuicStream> =
        BidiConnection(early.local, early.remote, early::completeHandshake, early::endConnection, End.Lost::class)

    fun uniConnection(early: Early): UniConnection<QuicSendStream, QuicReceiveStream> =
        UniConnection(early.local, early.remote, early::completeHandshake, early::endConnection)

    fun earlyBidiConnection(early: Early): EarlyBidiConnection<QuicStream> =
        EarlyBidiConnection(bidiConnection(early), early.remote::acceptEachEarly)

    fun earlyUniConnection(early: Early): EarlyUniConnection<QuicSendStream, QuicReceiveStream> =
        EarlyUniConnection(uniConnection(early), early.remote::acceptUniEachEarly)

    /** Hands the first ticket a server issues to [issued]. */
    private class FirstTicket : QuicSessionCache {
        val issued = CompletableDeferred<QuicSessionTicket>()

        override suspend fun take(server: QuicSessionKey): QuicSessionTicketState = QuicSessionTicketState.NotIssued

        override suspend fun keep(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) {
            issued.complete(ticket)
        }

        override suspend fun restore(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) = Unit
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val PRIME = "."
        val WAIT = 10.seconds
        val HELD_HANDSHAKE_BOUND = 3.seconds
    }
}

/** The server's end of the early connection: both openers, on the connection once the server offers it. */
internal class RemoteEnd(
    private val server: kotlinx.coroutines.Deferred<EarlyQuicConnection>,
) : com.ditchoom.io.BidiStreams<QuicStream>,
    UniStreams<QuicSendStream, QuicReceiveStream> {
    override suspend fun open(wait: Deadline): Outcome<QuicStream, StreamNotOpened> = server.await().open(wait)

    override suspend fun acceptEach(each: suspend (QuicStream) -> Unit): End = server.await().acceptEach(each)

    override suspend fun openUni(wait: Deadline): Outcome<QuicSendStream, StreamNotOpened> = server.await().openUni(wait)

    override suspend fun acceptUniEach(each: suspend (QuicReceiveStream) -> Unit): End = server.await().acceptUniEach(each)

    suspend fun acceptEachEarly(each: suspend (com.ditchoom.io.Arrival<QuicStream>) -> Unit): End = server.await().acceptEachEarly(each)

    suspend fun acceptUniEachEarly(each: suspend (com.ditchoom.io.Arrival<QuicReceiveStream>) -> Unit): End =
        server.await().acceptUniEachEarly(each)
}

/** A stream opened inside the 0-RTT block: finishing its send half is what lets the first flight leave. */
private class FlightGatedStream(
    private val inner: QuicStream,
    private val release: () -> Unit,
) : QuicStream {
    override val id get() = inner.id
    override val send: QuicSendStream = FlightGatedSend(inner.send, release)
    override val receive: QuicReceiveStream get() = inner.receive
}

private class FlightGatedSend(
    private val inner: QuicSendStream,
    private val release: () -> Unit,
) : QuicSendStream by inner {
    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> = inner.closeWrite().also { release() }
}
