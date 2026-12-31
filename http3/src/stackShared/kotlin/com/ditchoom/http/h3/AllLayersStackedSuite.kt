@file:OptIn(
    com.ditchoom.http.InternalHttpApi::class,
    ExperimentalSansIoApi::class,
    InternalSocketApi::class,
    EngineApi::class,
    InternalIoApi::class,
    com.ditchoom.io.ExperimentalIoApi::class,
    com.ditchoom.http.client.HttpBindingApi::class,
)

package com.ditchoom.http.h3

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.http.Authority
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.http.Status
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpOrigin
import com.ditchoom.http.client.Route
import com.ditchoom.http.client.http
import com.ditchoom.http.h1.Http1
import com.ditchoom.http.h2.H2Client
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.h2.Http2
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.webtransport.WebTransport
import com.ditchoom.http.h3.webtransport.WebTransportLimits
import com.ditchoom.http.h3.webtransport.WebTransportRequest
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.withSession
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.HostOptions
import com.ditchoom.io.datagram.LinkEnded
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.read
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Quic
import com.ditchoom.quic.QuicConnected
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Layer
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Selection
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.tcp.AlpnTestCertificate
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.LinkStats
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.Tcp
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.connectTcp
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.scaled
import com.ditchoom.transport.Connected
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Ended
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * Every layer's observer stacked on one config: one [Observer], one selection that names a mix of levels
 * (`AllLayers.Info + Tcp.Debug + DatagramLayer.Debug`), and every transport driven through its public entry point (or, where the library has
 * no live driver yet, its machine on the test kit): plain TCP, TCP with TLS, HTTP/1.1 over TCP, HTTP/2, QUIC, HTTP/3, WebTransport
 * and the datagram link. Each layer's facts must arrive, only facts the selection admits may arrive, and the TCP connection's
 * pulled [LinkStats] must agree with the totals its own end told.
 */
abstract class AllLayersStackedSuite : Http3LoopbackHarness() {
    /** Whether this platform's server identity must be PKCS#12 (Apple takes no PEM identity). */
    protected open val identityIsPkcs12: Boolean get() = false

    private class Told {
        private val channel = Channel<Observed>(Channel.UNLIMITED)
        val observer = Observer { channel.trySend(it) }
        val seen = ArrayList<Observed>()

        /** Reads what arrived until some fact of [layer] satisfying [matches] has; the bound is only for a fact that never comes. */
        suspend fun <T : Observed> await(
            layer: Layer<T>,
            matches: (Observed) -> Boolean = { true },
        ): Observed {
            seen.firstOrNull { layer.covers(it) && matches(it) }?.let { return it }
            return withTimeout(30.seconds.scaled) {
                while (true) {
                    val next = channel.receive()
                    seen += next
                    if (layer.covers(next) && matches(next)) return@withTimeout next
                }
                @Suppress("UNREACHABLE_CODE")
                error("unreachable")
            }
        }

        /** Takes in whatever else arrived by now. */
        fun drain() {
            while (true) seen += channel.tryReceive().getOrNull() ?: return
        }
    }

    private fun serverIdentity(): TlsIdentity =
        if (identityIsPkcs12) {
            TlsIdentity.pkcs12(
                BufferFactory.Default.wrap(Base64.decode(AlpnTestCertificate.P12_BASE64)),
                AlpnTestCertificate.P12_PASSWORD.toCharArray(),
            )
        } else {
            TlsIdentity.pem(
                BufferFactory.Default.wrap(AlpnTestCertificate.CERT_PEM.encodeToByteArray()),
                BufferFactory.Default.wrap(AlpnTestCertificate.KEY_PEM.encodeToByteArray()),
            )
        }

    private fun String.asBuffer() = BufferFactory.Default.wrap(encodeToByteArray())

    private suspend fun echoOnce(socket: TcpConnection) {
        val text = socket.read { readString() }.orReturn { return }
        socket.write(text.asBuffer()).orReturn { return }
        socket.read { readString() }
    }

    /** One text out and back over a TCP server of [serverConfig]; the client's connection, for a look at its counters. Null where the server cannot be built. */
    private suspend fun tcpRoundTrip(
        serverConfig: TransportConfig,
        clientConfig: TransportConfig,
        serverTls: ServerTls = ServerTls.Plaintext,
        clientTls: ClientTls = ClientTls.Plaintext,
    ): TcpConnection? {
        val server =
            TcpListener.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), serverTls, config = serverConfig).fold({ it }, { why ->
                val reason = (why as? NotBound.BadSetup.TlsSetup)?.fault
                if (reason == TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.ServerTlsUnsupported)) return null
                fail("not bound: $why")
            })
        var client: TcpConnection? = null
        try {
            coroutineScope {
                val serving = launch(Dispatchers.Default) { server.serve { echoOnce(this) } }
                connectTcp(Dial("127.0.0.1", server.port), clientTls, config = clientConfig) {
                    client = this
                    write("hello".asBuffer()).orReturn { fail("not sent: $it") }
                    assertEquals("hello", read { readString() }.orReturn { fail("not read: $it") })
                }.orReturn { fail("not connected: $it") }
                serving.cancelAndJoin()
            }
        } finally {
            server.stopAccepting()
        }
        return client
    }

    /** An HTTP/1.1 GET through the [HttpOrigin] client over TCP, answered by a server that reads the request head and says `ok`. */
    private suspend fun http1Exchange(config: TransportConfig) {
        val server =
            TcpListener
                .bind(
                    BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                    ServerTls.Plaintext,
                    config = TransportConfig.Default,
                ).orReturn {
                    fail("not bound: $it")
                }
        try {
            coroutineScope {
                val serving =
                    launch(Dispatchers.Default) {
                        server.serve {
                            val head = StringBuilder()
                            while (!head.endsWith("\r\n\r\n")) {
                                head.append(read { readString() }.orReturn { return@serve })
                            }
                            val answer = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".asBuffer()
                            write(answer).orReturn { return@serve }
                        }
                    }
                val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
                val http =
                    owner.http(
                        TcpConnection.transport(Dial("127.0.0.1", server.port), ClientTls.Plaintext, config = config),
                        Origin.Http("127.0.0.1", server.port),
                    )
                try {
                    val answer = http.call(Route(Method.Get, ReplaySafety.Safe)) { path("/") }.read(Bodies.Text)
                    assertEquals("ok", answer.orReturn { fail("no response: $it") })
                } finally {
                    owner.shutdown(Shutdown.Immediate)
                }
                serving.cancelAndJoin()
            }
        } finally {
            server.stopAccepting()
        }
    }

    /** An HTTP/2 client on a scripted link, past its handshake: it has no live driver yet, so its machine is run on the test kit. */
    private fun http2Handshake(config: TransportConfig) {
        val client = H2Client(H2Settings.Default, Scheme.Http, BufferFactory.Default, HttpWatch.of(config.watch, Where.Link("h2#stack")))
        val link = MachineHarness(client)
        link.room(1 shl 16)
        link.feed("\u0000\u0000\u0000\u0004\u0000\u0000\u0000\u0000\u0000") // the server's SETTINGS
        link.feed("\u0000\u0000\u0000\u0004\u0001\u0000\u0000\u0000\u0000") // its ACK of ours
        link.flush()
    }

    /** One HTTP/3 request and one WebTransport session on one QUIC connection, both ends observed. */
    private suspend fun quicHttp3WebTransport(config: TransportConfig) {
        val on = WebTransportUse.On(WebTransportLimits.Default.withSessions(4u))
        bindHttp3(
            port = 0,
            tlsConfig = testTlsConfig(),
            quicOptions = serverQuicOptions,
            connectionOptions = config,
            webTransport = on,
            onWebTransport = { offer -> offer.accept { awaitEnd() } },
            onRequest = { respond(h3Head(Status(404))) },
        ) {
            connectHttp3("localhost", port.number, clientQuicOptions, config, 15.seconds.scaled, webTransport = on) {
                val response =
                    request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/stack")))
                try {
                    assertEquals(404, response.status.code)
                } finally {
                    response.close()
                }
                val session = withSession(WebTransportRequest(Authority("localhost"), "/wt")) { }
                session.fold({ }, { fail("no session: $it") })
            }
        }
    }

    /** Two hosts over the virtual datagram net, one datagram from the first to the second, then both hosts closed. */
    private suspend fun datagramLink(
        config: TransportConfig,
        told: Told,
    ) {
        val memory = BufferFactory.Default
        val a = PeerKey.v4(5000, 0x0A000001u)
        val b = PeerKey.v4(3478, 0x0A000009u)
        val net = VirtualDatagramNet(memory, latencyNanos = 0L)
        val hostA = DatagramHost(OneShot(a, b), memory, HostOptions.Default.withWatch(config.watch))
        val hostB = DatagramHost(OneShot(b, a, send = false), memory, HostOptions.Default.withWatch(config.watch))
        hostA.add(a, net.link(a), Where.Link("udp#stack-a"))
        hostB.add(b, net.link(b), Where.Link("udp#stack-b"))
        hostA.turn(Nanos(0))
        hostB.turn(Nanos(1_000_000))
        hostA.close(Nanos(2_000_000))
        hostB.close(Nanos(2_000_000))
        told.await(DatagramLayer) { it is LinkEnded }
    }

    /** A machine that sends one datagram on its first flush, if it is the sender, and ignores what arrives. */
    private class OneShot(
        val from: PeerKey,
        val to: PeerKey,
        val send: Boolean = true,
    ) : DatagramMachine {
        private var sent = false

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) = Unit

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal.PeerRefusal,
            now: Nanos,
        ) = Unit

        override fun onReady(
            peer: PeerKey,
            on: PeerKey,
            info: LinkInfo,
            now: Nanos,
        ) = Unit

        override fun onCut(
            from: PeerKey,
            on: PeerKey,
            now: Nanos,
        ) = Unit

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal.LinkRefusal,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            if (send && !sent) {
                out.buffer(from).writeLong(1L)
                if (out.cut(to) == Put.Taken) sent = true
            }
            return DatagramWake.Idle
        }
    }

    @Test
    fun everyLayerTellsItsFactsToOneObserver() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val told = Told()
                val selection: Selection = AllLayers.Info + Tcp.Debug + DatagramLayer.Debug
                val config = connectionOptions.observe(selection, told.observer)

                // TCP: plain, and the connection's pulled counters agree with what its end told.
                val plain = tcpRoundTrip(TransportConfig.Default, config) ?: fail("TCP could not run")
                val connected = told.await(Tcp) { it is Connected && it.tls === Tls.None } as Connected
                val ended = told.await(Tcp) { it is Ended && it.at == connected.at } as Ended
                val counted = assertIs<LinkStats.Counted>(plain.stats())
                assertEquals(ended.totals.bytesIn, counted.bytesIn)
                assertEquals(ended.totals.bytesOut, counted.bytesOut)

                // TCP with TLS: the handshake's result rides the connection's facts. A platform with no TCP server TLS skips this part.
                if (tcpRoundTrip(
                        TransportConfig.Default,
                        config,
                        serverTls = TlsServerConfig.of(serverIdentity()),
                        clientTls = TlsConfig.Insecure,
                    ) !=
                    null
                ) {
                    told.await(Tcp) { it is Connected && it.tls is Tls.Negotiated }
                }

                http1Exchange(config)
                told.await(Http1)

                http2Handshake(config)
                told.await(Http2)

                quicHttp3WebTransport(config)
                told.await(Quic) { it is QuicConnected }
                told.await(Http3)
                told.await(WebTransport)

                datagramLink(config, told)
                told.await(DatagramLayer)

                told.drain()
                for (layer in listOf<Layer<*>>(Tcp, Http1, Http2, Quic, Http3, WebTransport, DatagramLayer)) {
                    assertTrue(told.seen.any { layer.covers(it) }, "no fact of $layer: ${told.seen.map { it::class.simpleName }}")
                }
                for (fact in told.seen) assertTrue(selection.admits(fact), "told a fact the selection does not admit: $fact")
            }
        }
}
