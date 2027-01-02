@file:OptIn(ExperimentalCoroutinesApi::class, ExperimentalSansIoApi::class, InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.http.Authority
import com.ditchoom.http.Status
import com.ditchoom.http.h3.Http3Alpn
import com.ditchoom.http.h3.client.forHttp3Client
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.H3ServerSettings
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.testkit.contract.StreamsTransportContract
import com.ditchoom.io.testkit.contract.StreamsTransportRig
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quicBufferFactory
import com.ditchoom.quic.quiche.core.edge.ConnectDeadline
import com.ditchoom.quic.quiche.core.edge.FakeDatagramChannel
import com.ditchoom.quic.quiche.core.edge.connectOverLent
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.loopOfItsOwn
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportSession
import com.ditchoom.webtransport.WebTransportStream
import com.ditchoom.webtransport.streamTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A transport over the streams of a WebTransport session whose datagrams cross a [FakeNetwork]: real HTTP/3 and quiche at both ends, and a
 * path of 5 ms each way on the test's virtual clock, so a run's stream, its codes and the session's end each arrive a crossing later.
 */
class StreamsTransportOnFakeNetworkTest : StreamsTransportContract<WebTransportAppErrorCode, WebTransportStream>({ OnFakeNetwork(it) })

private class OnFakeNetwork(
    memory: BufferFactory,
) : ContractFactory<StreamsTransportRig<WebTransportAppErrorCode, WebTransportStream>> {
    private val config = TransportConfig.Default.withBufferFactory(memory)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val over = CompletableDeferred<Unit>()
    private val closing = ArrayList<suspend () -> Unit>()

    /** Of its own, not the process's: those keep the memory the first connection of all brought, and this one's is counted. */
    private val loops = loopOfItsOwn(RealTime.Cost)

    override suspend fun create(): StreamsTransportRig<WebTransportAppErrorCode, WebTransportStream> {
        val scheduler = checkNotNull(currentCoroutineContext()[TestCoroutineScheduler]) { "not in a test" }
        val net = FakeNetwork(TestScope(scheduler))
        net.path(oneWay = 5.milliseconds)
        return withContext(Dispatchers.Default) { on(net) }
    }

    private suspend fun on(net: FakeNetwork): StreamsTransportRig<WebTransportAppErrorCode, WebTransportStream> {
        val served = net.udp(SERVER, PORT)
        val dialled = net.udp("client.test")
        val listener =
            assertIs<QuicServe.Serving<QuicListener<QuicConnection>>>(
                serveQuicOnCore(
                    FakeDatagramChannel.over(net, served),
                    platformTlsConfig(),
                    options.forServer().withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(2u))).forServer(),
                    memory = config.quicBufferFactory(),
                ),
            ).value
        val ofServer = CompletableDeferred<WebTransportSession>()
        scope.launch {
            listener.serve {
                serveHttp3(
                    config,
                    http3 = H3ServerSettings.Default.withWebTransport(WebTransportUse.On()),
                    onWebTransport = { offer ->
                        offer.accept {
                            ofServer.complete(this)
                            over.await()
                        }
                    },
                    onRequest = { respond(h3Head(Status.NotFound)) },
                ).let { }
            }
        }
        val connection =
            connectOverLent(
                FakeDatagramChannel.over(net, dialled),
                SocketAddress(IpAddress(net.addressOf(SERVER)), Port(PORT)),
                Host("localhost"),
                options,
                ConnectDeadline.after(30.seconds, config.clocks),
                config.quicBufferFactory(),
                loops,
                config,
            ).getOrElse { error("not connected across the fake network: $it") }
        val ofClient = CompletableDeferred<WebTransportSession>()
        scope.launch {
            connection.overHttp3(config, webTransport = WebTransportUse.On()) {
                withSession(WebTransportRequest(Authority("localhost"), "/wt")) {
                    ofClient.complete(this)
                    over.await()
                }.fold({ }, { error("no session: $it") })
            }
        }
        closing += { listener.closeAll() }
        val server = ofServer.await()
        return StreamsTransportRig(ofClient.await().streamTransport(), server, { WebTransportAppErrorCode(it.toUInt()) }) {
            server.close(WebTransportAppErrorCode(1u), said("over")).let { }
        }
    }

    override suspend fun dispose() {
        over.complete(Unit)
        for (close in closing) close()
        scope.coroutineContext.job.children
            .toList()
            .joinAll()
        loops.close()
    }

    private companion object {
        const val SERVER = "server.test"
        const val PORT = 4433
        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(Http3Alpn))
                .withCertificateCheck(CertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withIncomingStreams(IncomingStreams.Accept())
                .forHttp3Client(WebTransportTransport.On)
    }
}
