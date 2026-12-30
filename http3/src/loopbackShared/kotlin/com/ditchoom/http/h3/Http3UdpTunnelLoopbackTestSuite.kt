@file:OptIn(EngineApi::class, ExperimentalDatagramApi::class, ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.http.Authority
import com.ditchoom.http.Origin
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.tunnel.UdpProxyTemplate
import com.ditchoom.http.h3.tunnel.UdpProxyUse
import com.ditchoom.http.h3.tunnel.UdpRelayAddress
import com.ditchoom.http.h3.tunnel.UdpRelayChannel
import com.ditchoom.http.h3.tunnel.UdpRelayPorts
import com.ditchoom.http.h3.tunnel.UdpRelayRequest
import com.ditchoom.http.h3.tunnel.UdpRelayUse
import com.ditchoom.http.h3.tunnel.UdpTunnel
import com.ditchoom.http.h3.tunnel.UdpTunnelAdmit
import com.ditchoom.http.h3.tunnel.UdpTunnelNotOpened
import com.ditchoom.http.h3.tunnel.UdpTunnelRequest
import com.ditchoom.http.h3.tunnel.UdpTunnelRoom
import com.ditchoom.http.h3.tunnel.UdpTunnelTargets
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.bindQuic
import com.ditchoom.quic.quiche.connectQuic
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.scaled
import com.ditchoom.transport.DialCheck
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.HostResolver
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.udp.bindUdp
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * UDP through a real proxy (RFC 9298): a real client, a real proxy and a real target, each on its own sockets, with nothing but the
 * library's own entry points between them, on each platform that subclasses this.
 */
abstract class Http3UdpTunnelLoopbackTestSuite : Http3LoopbackHarness() {
    private val everyone = UdpProxyUse.On { UdpTunnelAdmit.Allow }

    /** This test's targets are on this host, which a proxy refuses by default. */
    private val anywhere = everyone.withTargets(UdpTunnelTargets.Checked(DialCheck.None))

    private val throughHere = UdpProxyTemplate.wellKnown(Authority("localhost"))

    private suspend fun <R> viaProxy(
        use: UdpProxyUse,
        proxyConfig: TransportConfig = connectionOptions,
        client: suspend Http3Connection.() -> R,
    ): R =
        com.ditchoom.http.h3.server
            .bindHttp3(
                Quiche,
                tls = testTlsConfig(),
                quicOptions = serverQuicOptions,
                config = proxyConfig,
                options = Http3ServerOptions.Default.withUdpProxy(use),
                onRequest = { respond(h3Head(Status(404))) },
            ) {
                com.ditchoom.http.h3.client
                    .connectHttp3(
                        Quiche,
                        Origin.Https("localhost", port.number),
                        clientQuicOptions.withDatagrams(DatagramSupport.Enabled()),
                        connectionOptions.withConnectTimeout(15.seconds.scaled),
                        block = client,
                    ).getOrElse { fail("HTTP/3 client not connected: $it") }
            }.getOrElse { fail("proxy not serving: $it") }

    private suspend fun Http3Connection.tunnelTo(
        host: String,
        port: Port,
    ): UdpTunnel = openUdpTunnel(UdpTunnelRequest(throughHere, Dial(host, port.number))).getOrElse { fail("no tunnel: $it") }

    private suspend fun Http3Connection.noTunnelTo(host: String): UdpTunnelNotOpened =
        assertIs(openUdpTunnel(UdpTunnelRequest(throughHere, Dial(host, 9))).fold({ fail("a tunnel to $host") }, { it }))

    /** Runs [body] beside a UDP echo on this host, given its port. */
    private suspend fun <R> besideAnEcho(body: suspend (Port) -> R): R =
        connectionScope(connectionOptions) {
            val echo = bindUdp(BindTo.loopback(LocalPort.Ephemeral)).getOrElse { fail("no echo: $it") }
            coroutineScope {
                val echoing = launch { echo.receiveEach { echo.send(it.peer, it.payload.unguarded()).let { } }.let { } }
                try {
                    body(echo.localAddress.port)
                } finally {
                    echoing.cancel()
                }
            }
        }

    private fun payload(
        size: Int,
        mark: Int,
    ): PlatformBuffer =
        BufferFactory.deterministic().allocate(size.bytes).apply {
            repeat(size) { writeByte((it + mark).toByte()) }
            resetForRead()
        }

    /** Sends [size] octets until they come back: UDP may lose any of them. */
    private suspend fun UdpTunnel.echoes(
        size: Int,
        mark: Int,
    ) = coroutineScope {
        val sending =
            launch {
                val bytes = payload(size, mark)
                try {
                    while (true) {
                        bytes.position(0)
                        assertEquals(DatagramSend.Sent, send(bytes))
                        kotlinx.coroutines.delay(500)
                    }
                } finally {
                    bytes.freeIfNeeded()
                }
            }
        while (true) {
            val same =
                when (
                    val got =
                        receive { datagram ->
                            val octets = datagram.payload
                            octets.remaining == size && (0 until size).all { octets.readByte() == (it + mark).toByte() }
                        }
                ) {
                    is DatagramReceipt.Received -> got.value
                    is DatagramReceipt.Closed -> fail("closed: ${got.end}")
                }
            if (same) break
        }
        sending.cancel()
    }

    @Test
    fun packetsReachARealTargetAndComeBack() =
        runHttp3LoopbackTest {
            besideAnEcho { port ->
                viaProxy(anywhere) {
                    val tunnel = tunnelTo("127.0.0.1", port)
                    tunnel.echoes(1, 1)
                    tunnel.echoes(1_000, 2)
                    tunnel.close()
                    assertIs<End.WeClosed>(tunnel.awaitEnd())
                }
            }
        }

    /** QUIC to a server the client never sends a packet to: its own handshake, streams and encryption, through the tunnel. */
    @Test
    fun quicRunsThroughTheTunnel() =
        runHttp3LoopbackTest {
            val alpn = Alpn("inner")
            bindQuic(Quiche, BindTo.loopback(LocalPort.Ephemeral), alpn, testTlsConfig(), serverQuicOptions) {
                val target = this
                coroutineScope {
                    val serving =
                        launch {
                            target.serve {
                                acceptEachStream {
                                    val stream = this as QuicStream
                                    val asked = stream.receive.retainAll(1.MiB).orReturn { return@acceptEachStream }
                                    val whole = asked.use { it.contiguous() }
                                    stream.send.seam
                                        .write(whole, SendEnd.Finish)
                                        .let { }
                                    whole.freeIfNeeded()
                                }
                            }
                        }
                    viaProxy(anywhere) {
                        val tunnel = tunnelTo("127.0.0.1", target.port)
                        assertEquals(UdpTunnelRoom.Enough, withTimeout(15.seconds.scaled) { tunnel.awaitRoomFor(1_200.bytes) })
                        connectionScope(connectionOptions) {
                            val inner =
                                connectQuic(Quiche, tunnel, Host("localhost"), alpn, clientQuicOptions, 10.seconds.scaled)
                                    .getOrElse { fail("no QUIC through the tunnel: $it, ${tunnel.counts}") }
                            val text = "q".repeat(100_000)
                            val back =
                                inner
                                    .openStream {
                                        val sent = textBuffer(text)
                                        send.seam.write(sent, SendEnd.Finish).let { }
                                        sent.freeIfNeeded()
                                        receive.retainAll(1.MiB).orReturn { fail("no answer: $it") }.use { it.contiguous() }
                                    }.getOrElse { fail("no stream: $it") }
                            assertEquals(text, back.readText(back.remaining()))
                            back.freeIfNeeded()
                        }
                        assertTrue(tunnel.counts.received > 80, "it went through the tunnel: ${tunnel.counts}")
                        tunnel.close()
                    }
                    serving.cancel()
                }
            }.getOrElse { fail("target not serving: $it") }
        }

    /** What a proxy refuses unless its app says otherwise: every address that is this host's, a private network's or no host's. */
    @Test
    fun aProxyRefusesEveryAddressThatIsNotPublic() =
        runHttp3LoopbackTest {
            viaProxy(everyone) {
                val inside =
                    listOf(
                        "127.0.0.1",
                        "::1",
                        "0.0.0.0",
                        "::",
                        "10.0.0.1",
                        "172.16.0.1",
                        "192.168.0.1",
                        "100.64.0.1",
                        "169.254.169.254",
                        "fe80::1",
                        "fc00::1",
                        "224.0.0.1",
                        "ff02::1",
                        "255.255.255.255",
                        "::ffff:127.0.0.1",
                        "::ffff:10.0.0.1",
                        // An IPv4 address inside an IPv6 one: NAT64, 6to4, IPv4-compatible, Teredo.
                        "64:ff9b::7f00:1",
                        "64:ff9b::a00:1",
                        "64:ff9b:1::a00:1",
                        "2002:7f00:1::1",
                        "::7f00:1",
                        "2001::1",
                        "168.63.129.16",
                        "localhost",
                    )
                for (host in inside) {
                    val refused = assertIs<UdpTunnelNotOpened.NotGranted.Refused>(noTunnelTo(host), host)
                    assertEquals(403, refused.status.code, host)
                }
            }
        }

    /** The names of this host in the spellings a resolver takes; the loose IPv4 ones are no host at all (UdpProxyPathTests). */
    @Test
    fun aLooselyWrittenLoopbackAddressIsNoWayIn() =
        runHttp3LoopbackTest {
            viaProxy(everyone) {
                for (host in listOf("localhost.", "LOCALHOST")) {
                    val refused = assertIs<UdpTunnelNotOpened.NotGranted.Refused>(noTunnelTo(host), host)
                    assertTrue(refused.status.code in setOf(403, 502), "$host: ${refused.status.code}")
                }
            }
        }

    /** A name is resolved once, and the address it gave is the one judged: a second answer is never asked for. */
    @OptIn(ExperimentalAtomicApi::class)
    @Test
    fun aNameThatLeadsInsideIsRefusedByItsAddress() =
        runHttp3LoopbackTest {
            val asked = AtomicInt(0)
            val rebinding =
                HostResolver {
                    asked.addAndFetch(1)
                    Resolution.Resolved(listOf(IpAddress("127.0.0.1")))
                }
            viaProxy(everyone, connectionOptions.withNameResolution(NameResolution.Via(rebinding))) {
                val refused = assertIs<UdpTunnelNotOpened.NotGranted.Refused>(noTunnelTo("innocent.example"))
                assertEquals(403, refused.status.code)
                assertTrue("destination_ip_prohibited" in refused.fields.toQpack().toString(), "${refused.fields.toQpack()}")
                assertTrue("127.0.0.1" !in refused.fields.toQpack().toString(), "the address is not said")
            }
            assertEquals(1, asked.load())
        }

    /** The app's own check of the config still holds behind the proxy's. */
    @Test
    fun theConfigsOwnCheckHoldsToo() =
        runHttp3LoopbackTest {
            val none =
                DialCheck {
                    com.ditchoom.transport.DialAnswer
                        .Refuse(
                            com.ditchoom.transport.DialRefusal
                                .Stated("no"),
                        )
                }
            viaProxy(anywhere, connectionOptions.withDialCheck(none)) {
                assertEquals(403, assertIs<UdpTunnelNotOpened.NotGranted.Refused>(noTunnelTo("127.0.0.1")).status.code)
            }
        }

    /** The connection under it goes: the tunnel says so, and a send on it is dropped. */
    @Test
    fun aProxyThatDiesEndsTheTunnel() =
        runHttp3LoopbackTest {
            besideAnEcho { port ->
                val tunnel =
                    viaProxy(anywhere) {
                        tunnelTo("127.0.0.1", port).also { it.echoes(4, 1) }
                    }
                val end = withTimeout(15.seconds.scaled) { tunnel.awaitEnd() }
                assertTrue(end !is End.Violated, "$end")
                assertEquals(DatagramSend.Dropped.Closed, payload(1, 1).let { bytes -> tunnel.send(bytes).also { bytes.freeIfNeeded() } })
            }
        }

    /** This host stands for the public one: its ports are the relays'. */
    private val giving =
        anywhere.withRelay(
            UdpRelayUse.On(UdpRelayAddress.V4(IpAddress("127.0.0.1") as IpAddress.V4), UdpRelayPorts(Port(21_000), Port(29_999))) {
                UdpTunnelAdmit.Allow
            },
        )

    private val inner = Alpn("inner")

    /** Has an address at the proxy, and answers every stream of whoever dials it with what it said. */
    private suspend fun Http3Connection.servesAtTheProxy(body: suspend (UdpRelayChannel) -> Unit) {
        openUdpRelay(UdpRelayRequest(throughHere)) {
            val relay = this
            assertEquals(UdpTunnelRoom.Enough, withTimeout(15.seconds.scaled) { awaitRoomFor(1_200.bytes) })
            connectionScope(connectionOptions) {
                val listener = bindQuic(Quiche, relay, inner, testTlsConfig(), serverQuicOptions).getOrElse { fail("not served: $it") }
                coroutineScope {
                    val serving =
                        launch {
                            listener.serve {
                                acceptEachStream {
                                    val stream = this as QuicStream
                                    val asked = stream.receive.retainAll(1.MiB).orReturn { return@acceptEachStream }
                                    val whole = asked.use { it.contiguous() }
                                    stream.send.seam
                                        .write(whole, SendEnd.Finish)
                                        .let { }
                                    whole.freeIfNeeded()
                                }
                            }
                        }
                    body(relay)
                    serving.cancel()
                }
            }
        }.getOrElse { fail("no address at the proxy: $it") }
    }

    private suspend fun QuicConnection.echoesAText() {
        val text = "r".repeat(100_000)
        val back =
            openStream {
                val sent = textBuffer(text)
                send.seam.write(sent, SendEnd.Finish).let { }
                sent.freeIfNeeded()
                receive.retainAll(1.MiB).orReturn { fail("no answer: $it") }.use { it.contiguous() }
            }.getOrElse { fail("no stream: $it") }
        assertEquals(text, back.readText(back.remaining()))
        back.freeIfNeeded()
    }

    /** A QUIC client that knows nothing of any of this dials the address the proxy gave, and reaches the end behind it. */
    @Test
    fun anyQuicClientReachesAServerThatHasNoAddress() =
        runHttp3LoopbackTest {
            viaProxy(giving) {
                servesAtTheProxy { relay ->
                    connectionScope(connectionOptions) {
                        val dialled = Dial("127.0.0.1", relay.localAddress.port.number)
                        connectQuic(
                            Quiche,
                            dialled,
                            inner,
                            clientQuicOptions,
                        ) { echoesAText() }.getOrElse { fail("not reached: $it, ${relay.counts}") }
                    }
                    assertTrue(relay.counts.received > 80, "it went through the relay: ${relay.counts}")
                }
            }
        }

    /** Two ends that see nothing but the proxy: one has an address there, and the other's tunnel leads to it. */
    @Test
    fun twoClientsReachEachOtherThroughTheProxyAlone() =
        runHttp3LoopbackTest {
            viaProxy(giving) {
                servesAtTheProxy { relay ->
                    openUdpTunnel(UdpTunnelRequest(throughHere, Dial("127.0.0.1", relay.localAddress.port.number))) {
                        val tunnel = this
                        assertEquals(UdpTunnelRoom.Enough, withTimeout(15.seconds.scaled) { awaitRoomFor(1_200.bytes) })
                        connectionScope(connectionOptions) {
                            connectQuic(Quiche, tunnel, Host("localhost"), inner, clientQuicOptions, 10.seconds.scaled)
                                .getOrElse { fail("not reached: $it, ${relay.counts}") }
                                .echoesAText()
                        }
                    }.getOrElse { fail("no tunnel: $it") }
                }
            }
        }

    /** The rule that nobody can be aimed at, on a real socket: whoever did not write gets nothing, and this host's own addresses are refused. */
    @Test
    fun aRelayReachesNobodyWhoDidNotWrite() =
        runHttp3LoopbackTest {
            besideAnEcho { port ->
                viaProxy(giving) {
                    openUdpRelay(UdpRelayRequest(throughHere)) {
                        val stranger = SocketAddress(IpAddress("127.0.0.1"), port)
                        // What the echo got it would send back.
                        val bytes = payload(8, 1)
                        repeat(20) {
                            bytes.position(0)
                            assertEquals(DatagramSend.Sent, send(stranger, bytes))
                        }
                        bytes.freeIfNeeded()
                        knocksAndIsNamed(this)
                        assertEquals(1L, counts.received, "the caller's word, and nothing of the echo's")
                    }.getOrElse { fail("no address: $it") }
                }
            }
        }

    /** Somebody writes to [relay] until it heard one word, which names the writer. */
    private suspend fun knocksAndIsNamed(relay: UdpRelayChannel) =
        connectionScope(connectionOptions) {
            val caller = bindUdp(BindTo.loopback(LocalPort.Ephemeral)).getOrElse { fail("no socket: $it") }
            val word = payload(3, 7)
            coroutineScope {
                val heard = async { relay.receive { it.peer.port } }
                while (!heard.isCompleted) {
                    word.position(0)
                    caller.send(relay.localAddress, word).let { }
                    withTimeoutOrNull(500) { heard.join() }
                }
                val got = assertIs<DatagramReceipt.Received<Port>>(heard.await())
                assertEquals(caller.localAddress.port, got.value)
            }
            word.freeIfNeeded()
        }
}
