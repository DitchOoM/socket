
@file:OptIn(ExperimentalSansIoApi::class, InternalQuicApi::class)

package com.ditchoom.webtransport.testkit

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.h3.Http3Alpn
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.http.h3.server.forWebTransportServer
import com.ditchoom.http.h3.server.serveWebTransport
import com.ditchoom.http.h3.webtransport.Http3WebTransport
import com.ditchoom.http.h3.webtransport.Http3WebTransportOptions
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.io.Arrival
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.read
import com.ditchoom.io.testkit.contract.BidiConnection
import com.ditchoom.io.testkit.contract.BidiPair
import com.ditchoom.io.testkit.contract.PairClose
import com.ditchoom.io.testkit.contract.ResettablePair
import com.ditchoom.io.testkit.contract.StoppablePair
import com.ditchoom.io.testkit.contract.StreamsTransportRig
import com.ditchoom.io.testkit.contract.UniConnection
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportFailure
import com.ditchoom.webtransport.WebTransportReceiveStream
import com.ditchoom.webtransport.WebTransportRejected
import com.ditchoom.webtransport.WebTransportSendStream
import com.ditchoom.webtransport.WebTransportServerSession
import com.ditchoom.webtransport.WebTransportSession
import com.ditchoom.webtransport.WebTransportStream
import com.ditchoom.webtransport.connectWebTransport
import com.ditchoom.webtransport.streamTransport
import com.ditchoom.webtransport.testkit.contract.WebTransportContractRig
import com.ditchoom.webtransport.testkit.contract.WebTransportSessions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The real HTTP/3 WebTransport engine behind the WebTransport contracts: a loopback server and a client over quiche, made per
 * fixture and closed by [close]. A session's server end is the neutral session of the offer the server accepted.
 */
internal class Http3WebTransportRig(
    /** The server's: its buffers above all. */
    private val served: TransportConfig = TransportConfig.Default,
    /** How many bidirectional streams the client lets the server have at once. */
    private val streams: QuicStreamLimit = QuicStreamLimit.Default,
) : WebTransportContractRig {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val owner = ConnectionScope(scope)
    private val tls = engineTestTlsConfig()
    private val options = QuicClientOptions.Default.withCertificateCheck(QuicCertificateCheck.Skipped)

    private val dials = HeardDials()

    /** The connection under the client's session, once [sessions] answered. */
    fun dialed(): QuicConnection = dials.last.getCompleted()

    private val engine =
        Http3WebTransport(
            dials,
            Http3WebTransportOptions.Default.withQuic(options.withIncomingStreams(IncomingStreams.Accept(bidirectional = streams))),
        )

    /** quiche, whose client connection a test can ask for: a session shows none of the connection it runs on. */
    @OptIn(InternalSocketApi::class)
    private class HeardDials : QuicEngine by Quiche {
        val last = CompletableDeferred<QuicConnection>()

        override suspend fun connect(
            to: Dial,
            options: QuicClientOptions,
            transport: TransportConfig,
            timeout: Duration,
        ): QuicConnect<QuicConnection> =
            Quiche.connect(to, options, transport, timeout).also { if (it is QuicConnect.Connected) last.complete(it.value) }
    }

    /** The server's block threw on purpose. */
    private class ServerBlockFailed : IllegalStateException("the server's block failed")

    /**
     * The one address the server binds and the client dials: a name would be resolved by the platform, which may answer the other
     * family first (the server then refuses the dial on the address it never bound).
     */
    private val loopbackText = "127.0.0.1"
    private val loopback = IpAddress(loopbackText)

    /** The accepting handlers of the pairs end first: a stream lives as long as the `each` block it was handed to. */
    private val streamsLetGo = ArrayList<suspend () -> Unit>()

    /** The client ends close before the serving ones. */
    private val clientClosing = ArrayList<suspend () -> Unit>()
    private val serverClosing = ArrayList<suspend () -> Unit>()

    suspend fun close() {
        for (close in streamsLetGo + clientClosing.asReversed() + serverClosing.asReversed()) runCatching { close() }
        scope.cancel()
    }

    override suspend fun sessions(): WebTransportSessions = withContext(Dispatchers.Default) { sessionsOnTheClock() }

    private suspend fun sessionsOnTheClock(): WebTransportSessions {
        val server = CompletableDeferred<WebTransportServerSession>()
        val fails = CompletableDeferred<Unit>()
        val port = CompletableDeferred<Int>()
        val stop = CompletableDeferred<Unit>()
        val serving =
            scope.launch {
                // On a listener, as one a relay hands out is served; `bindHttp3` with its own port is the plain server's below and :http3's.
                bindQuic(
                    Quiche,
                    BindTo.at(loopback, LocalPort.Ephemeral),
                    Alpn(Http3Alpn),
                    tls,
                    options.forServer().forWebTransportServer(),
                    served,
                ) {
                    val listener = this
                    port.complete(listener.port.number)
                    coroutineScope {
                        val offers =
                            launch {
                                listener.serveWebTransport(config = served) { offer ->
                                    offer.accept {
                                        server.complete(this)
                                        // The session is closed when this block ends: it ends with the session, or when it is to fail.
                                        val session = this
                                        coroutineScope {
                                            val ended = async { session.awaitEnd() }
                                            select {
                                                ended.onAwait { }
                                                fails.onAwait { throw ServerBlockFailed() }
                                            }
                                        }
                                    }
                                }
                            }
                        stop.await()
                        listener.stopAccepting()
                        offers.join()
                    }
                }.getOrElse { fail("the QUIC server is not serving: $it") }
            }
        serverClosing +=
            {
                stop.complete(Unit)
                serving.join()
            }
        val bound = withTimeout(WAIT) { port.await() }
        val client =
            owner
                .connectWebTransport(engine, Url.Https("https://$loopbackText:$bound/wt"))
                .getOrElse { fail("the client did not connect: $it") }
        clientClosing += { client.close() }
        return WebTransportSessions(client, withTimeout(WAIT) { server.await() }) { fails.complete(Unit) }
    }

    // ---- datagrams, carried or not ----------------------------------------------------------------------------

    /**
     * What a client's dial answers when the server it reaches runs plain HTTP/3: no WebTransport setting, no HTTP/3 datagrams and no
     * `max_datagram_frame_size`. A WebTransport session is established only when the peer carries datagrams, so there is no session, and
     * so no `datagrams` answer, to ask: the dial itself is refused.
     */
    suspend fun plainServerDial(): WebTransportFailure = withContext(Dispatchers.Default) { plainServerDialOnTheClock() }

    private suspend fun plainServerDialOnTheClock(): WebTransportFailure {
        val port = CompletableDeferred<Int>()
        val stop = CompletableDeferred<Unit>()
        val serving =
            scope.launch {
                bindHttp3(
                    Quiche,
                    tls = tls,
                    at = BindTo.at(loopback, LocalPort.Ephemeral),
                    quicOptions = options.forServer(),
                    options = Http3ServerOptions.Default.withWebTransport(WebTransportUse.Off),
                    onWebTransport = { fail("a plain HTTP/3 server serves no WebTransport") },
                    onRequest = { respond(ResponseHead(Status.NotFound, HttpVersion.Http3, Fields.Empty)) },
                ) {
                    port.complete(this.port.number)
                    stop.await()
                }.getOrElse { fail("the HTTP/3 server is not serving: $it") }
            }
        serverClosing +=
            {
                stop.complete(Unit)
                serving.join()
            }
        val bound = withTimeout(WAIT) { port.await() }
        val session =
            owner
                .connectWebTransport(engine, Url.Https("https://$loopbackText:$bound/wt"))
                .getOrElse { failure ->
                    return (failure as? WebTransportRejected)?.failure ?: fail("the dial failed another way: $failure")
                }
        clientClosing += { session.close() }
        fail("a plain HTTP/3 server was dialed for a session")
    }

    // ---- one stream, both ends ------------------------------------------------------------------------------

    private suspend fun streamPair(): Pair<WebTransportStream, WebTransportStream> = withClient().let { it.left to it.right }

    /** Both ends of a stream, and the session that opened it. */
    private class ClientPair(
        val left: WebTransportStream,
        val right: WebTransportStream,
        val client: WebTransportSession,
    )

    private suspend fun withClient(): ClientPair =
        withContext(Dispatchers.Default) {
            val sessions = sessions()
            val arrivals = Channel<WebTransportStream>(Channel.UNLIMITED)
            // The accepted end lives as long as the `each` block it was handed to: a pair is used by the whole contract case, so
            // its block ends when the fixture is closed, before either session is.
            val letGo = CompletableDeferred<Unit>()
            val returned = CompletableDeferred<Unit>()
            scope.async {
                sessions.server.acceptEach { arrival ->
                    try {
                        arrivals.send((arrival as Arrival.Confirmed).stream)
                        letGo.await()
                    } finally {
                        returned.complete(Unit)
                    }
                }
            }
            streamsLetGo +=
                {
                    letGo.complete(Unit)
                    withTimeout(WAIT) { returned.await() }
                }
            val left = (sessions.client.open() as StreamOpen.Opened).stream
            left.write { writeText(PRIME) }.fold({ }, { fail("the priming write failed: $it") })
            val right = withTimeout(WAIT) { arrivals.receive() }
            right.read { readString(PRIME.length) }.fold({ }, { fail("the priming read failed: $it") })
            ClientPair(left, right, sessions.client)
        }

    /** [streamPair]; a session has one close, and what ends a stream at once is its reset. */
    override suspend fun bidiPair(): BidiPair {
        val pair = withClient()
        return BidiPair(pair.left, pair.right, PairClose({ pair.client.close() }, { pair.left.reset(WebTransportAppErrorCode(1u)) }))
    }

    override suspend fun resettablePair(): ResettablePair<WebTransportAppErrorCode, WebTransportStream> =
        streamPair().let { (left, right) -> ResettablePair(left, right) { WebTransportAppErrorCode(it.toUInt()) } }

    override suspend fun stoppablePair(): StoppablePair<WebTransportAppErrorCode, WebTransportStream> =
        streamPair().let { (left, right) -> StoppablePair(left, right) { WebTransportAppErrorCode(it.toUInt()) } }

    /**
     * The server's transport over its session's streams, of which the client allows as many as [streams] says. The server's and not the
     * client's: a listener owns its loops, so all the memory it was given comes back with it, while a client's loops are the process's and
     * keep what the first connection of all brought.
     */
    suspend fun streamsTransport(): StreamsTransportRig<WebTransportAppErrorCode, WebTransportStream> =
        sessions().let {
            StreamsTransportRig(it.server.streamTransport(), it.client, { code -> WebTransportAppErrorCode(code.toUInt()) }) {
                it.client.close(WebTransportAppErrorCode(1u), "over").let { }
            }
        }

    // ---- one session ------------------------------------------------------------------------------------------

    // Ending the connection is the client closing the session; the verb does not suspend, and the suites open and accept right after it.
    private fun endFrom(client: WebTransportSession): () -> Unit =
        { recordedBlocking { withContext(Dispatchers.Default) { client.close() } } }

    override suspend fun bidiConnection(): BidiConnection<WebTransportStream> =
        sessions().let { BidiConnection(it.client, it.server, {}, endFrom(it.client)) }

    override suspend fun uniConnection(): UniConnection<WebTransportSendStream, WebTransportReceiveStream> =
        sessions().let { UniConnection(it.client, it.server, {}, endFrom(it.client)) }

    private companion object {
        const val PRIME = "."
        val WAIT = 10.seconds
    }
}
