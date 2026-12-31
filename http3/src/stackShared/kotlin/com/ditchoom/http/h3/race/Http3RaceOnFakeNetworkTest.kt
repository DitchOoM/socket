@file:OptIn(
    ExperimentalHttpApi::class,
    InternalHttpApi::class,
    InternalSocketApi::class,
    InternalQuicApi::class,
    ExperimentalCoroutinesApi::class,
)

package com.ditchoom.http.h3.race

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.NeitherConnected
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.get
import com.ditchoom.http.client.httpClientOn
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.client.Http3Connector
import com.ditchoom.http.h3.client.PushedStream
import com.ditchoom.http.h3.clientUniIds
import com.ditchoom.http.h3.uniSinks
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.MigrationSupport
import com.ditchoom.quic.QuicCandidateRace
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.tcp.Reach
import com.ditchoom.tcp.ServerTls
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * `Versions.Http3First` over a [FakeNetwork]: the public client, this module's HTTP/3 connector and the network's TCP, on the test's virtual
 * clock. QUIC's handshake is one datagram across the path and one back, so how long it takes is the path's, and a network that drops UDP is a
 * server that never answers. HTTP/3 answers 201 and TCP answers 200 so the status says which connection carried a call.
 */
@OptIn(ExperimentalAtomicApi::class)
class Http3RaceOnFakeNetworkTest {
    /** The QUIC dials of one test: how many began, how many were given up, and how many sockets of them are open. */
    @OptIn(InternalSocketApi::class)
    private class Dials(
        private val net: FakeNetwork,
        private val scheduler: kotlinx.coroutines.test.TestCoroutineScheduler,
    ) : QuicEngine {
        val began = AtomicInt(0)
        val givenUp = AtomicInt(0)
        val socketsOpen = AtomicInt(0)
        var failAtOnce = false

        /** Answered by [serverAnswers] or never. */
        var serverAnswers = true

        override val peerCertificates: PeerCertificateSupport get() = PeerCertificateSupport.Unavailable
        override val migration: MigrationSupport get() = MigrationSupport.Unavailable

        override suspend fun connect(
            to: Dial,
            options: QuicClientOptions,
            transport: TransportConfig,
            timeout: Duration,
        ): QuicConnect<QuicConnection> {
            began.fetchAndAdd(1)
            if (failAtOnce) return QuicConnect.Failed(QuicConnectionEnd.Network.Gone.NoPathLeft)
            val socket = net.udp("client.test")
            socketsOpen.fetchAndAdd(1)
            try {
                socket.send(
                    BufferFactory.managed().allocate(1.bytes).also {
                        it.writeByte(1)
                        it.resetForRead()
                    },
                    HOST,
                    QUIC_PORT,
                )
                socket.receive()
            } catch (e: CancellationException) {
                givenUp.fetchAndAdd(1)
                throw e
            } finally {
                withContext(NonCancellable) {
                    socket.close()
                    socketsOpen.fetchAndAdd(-1)
                }
            }
            return QuicConnect.Connected(
                connection(),
                QuicCandidateRace.Unopposed(SocketAddress(IpAddress(net.addressOf(HOST)), Port(QUIC_PORT))),
            )
        }

        override suspend fun serve(
            at: BindTo,
            tls: QuicTlsConfig,
            options: QuicServerOptions,
            transport: TransportConfig,
        ): QuicServe<QuicListener<QuicConnection>> = error("not a server")

        override suspend fun serveEarly(
            at: BindTo,
            tls: QuicTlsConfig,
            options: QuicServerOptions,
            transport: TransportConfig,
        ): QuicServe<QuicListener<EarlyQuicConnection>> = error("not a server")

        private fun connection(): QuicConnection {
            val streams =
                ArrayDeque<QuicStream>(
                    List(STREAMS) {
                        val wire = PushedStream()
                        wire.push(H3Wire.headers(":status" to "201"))
                        wire.finish()
                        FakeStream(4L * it, wire)
                    },
                )
            return FakeQuicConnection(
                ArrayDeque(uniSinks(*clientUniIds)),
                incoming =
                    flow {
                        emit(H3Wire.control(3))
                        awaitCancellation()
                    },
                bidi = streams,
                dispatcher = StandardTestDispatcher(scheduler),
            )
        }
    }

    /** The server: answers the client's datagram at once while [Dials.serverAnswers], and answers TCP connections HTTP/1.1 200. */
    private class World(
        val test: TestScope,
    ) {
        val net = FakeNetwork(test)
        val dials = Dials(net, test.testScheduler)
        val tcpAccepted = AtomicInt(0)

        init {
            net.host(HOST) {
                val server = net.udp(HOST, QUIC_PORT)
                launch {
                    while (true) {
                        val asked = server.receive()
                        if (dials.serverAnswers) server.send(asked.payload, asked.fromHost, asked.fromPort)
                    }
                }
                launch {
                    net
                        .bindTcp(BindTo.anyAddress(Port(443)), ServerTls.Plaintext, config = net.config().leaked()) {
                            serve {
                                tcpAccepted.fetchAndAdd(1)
                                var seen = ""
                                readEach {
                                    seen += readString()
                                    if (seen.contains("\r\n\r\n")) {
                                        seen = ""
                                        write { writeText("HTTP/1.1 200 X\r\ncontent-length: 0\r\n\r\n") }.let { }
                                    }
                                }.let { }
                            }
                        }.let { }
                }
            }
        }

        suspend fun <R> client(
            versions: Versions = Versions.Http3First,
            block: suspend (HttpClient) -> R,
        ): R =
            connectionScope(net.config().leaked()) {
                val owner = this
                val http =
                    owner.httpClientOn(
                        HttpSettings.Default.withConnector(Http3Connector(owner, dials, QuicClientOptions.Default)).withVersions(versions),
                        Reach.Through(net),
                    )
                try {
                    block(http)
                } finally {
                    http.shutdown(Shutdown.Immediate).let { }
                }
            }
    }

    private fun HttpResult<*>.status(): Int = assertIs<HttpResult.Success<*>>(this, "$this").status.code

    @Test
    fun quicUpWithinTheHeadStartCarriesTheCallAndTcpNeverDials() =
        recordedTest {
            val w = World(this)
            w.net.path(oneWay = 50.milliseconds)
            var took = 0L
            w.client { http ->
                val got = http.get(URL, Bodies.Discard).status()
                assertEquals(
                    201,
                    got,
                    "quic dials=${w.dials.began.load()} tcp dials=${w.net.dials(HOST)} at ${testScheduler.currentTime} ms",
                )
            }
            assertEquals(1, w.dials.began.load())
            assertEquals(0, w.net.dials(HOST), "TCP never dialled")
            assertTrue(took < 250, "the call took $took ms of the path's time")
        }

    @Test
    fun aNetworkThatDropsUdpAnswersOverTcpAfterTheHeadStartAndTheQuicDialLeavesNothing() =
        recordedTest {
            val w = World(this)
            w.dials.serverAnswers = false
            w.net.path(oneWay = 10.milliseconds)
            w.client { http ->
                assertEquals(200, http.get(URL, Bodies.Discard).status())
                assertEquals(1, w.net.dials(HOST))
                assertTrue(testScheduler.currentTime >= 250, "TCP waited for QUIC's head start: ${testScheduler.currentTime} ms")
                runCurrent()
                assertEquals(1, w.dials.givenUp.load(), "the dial that lost was cancelled")
                assertEquals(0, w.dials.socketsOpen.load(), "and closed its socket")
            }
        }

    @Test
    fun quicSlowerThanTheHeadStartButBeforeTcpCarriesTheCall() =
        recordedTest {
            val w = World(this)
            // The handshake needs 2 x 200 ms. TCP starts at 250 ms and needs as much again: QUIC is first, by 250 ms.
            w.net.path(oneWay = 200.milliseconds)
            w.client { http ->
                assertEquals(201, http.get(URL, Bodies.Discard).status())
                assertEquals(1, w.net.dials(HOST), "TCP did dial beside it")
                runCurrent()
                assertEquals(0, w.dials.socketsOpen.load())
                assertEquals(0, w.tcpAccepted.load(), "the TCP dial was given up before the server accepted it")
            }
        }

    @Test
    fun bothDialsFailingGivesOneFailureThatNamesBoth() =
        recordedTest {
            val w = World(this)
            w.dials.failAtOnce = true
            w.net.refuse(HOST, 443)
            w.client { http ->
                val result = http.get(URL, Bodies.Discard)
                val failed = assertIs<HttpResult.NotSent>(result, "$result")
                val both = assertIs<NeitherConnected>(failed.why, "${failed.why}")
                assertTrue("HostUnreachable" in both.http3.toString(), "QUIC's failure: ${both.http3}")
                assertTrue("PortClosed" in both.tcp.toString(), "TCP's failure: ${both.tcp}")
            }
        }

    @Test
    fun anOriginThatLostToTcpIsNotAskedOverQuicForAMinuteThenTwoAndHttp3WinningClearsIt() =
        recordedTest {
            val w = World(this)
            w.dials.serverAnswers = false
            w.net.path(oneWay = 10.milliseconds)
            w.client { http ->
                assertEquals(200, http.get(URL, Bodies.Discard).status())
                assertEquals(1, w.dials.began.load())
                runCurrent()
                // Within the minute: TCP at once, QUIC not asked.
                advanceTimeBy(59.seconds)
                val before = testScheduler.currentTime
                assertEquals(200, http.get(URL, Bodies.Discard).status())
                assertEquals(1, w.dials.began.load(), "not asked again within a minute")
                assertTrue(testScheduler.currentTime - before < 250, "and the call lost no head start")
                // Past the minute: asked, loses again; the pause doubles.
                advanceTimeBy(2.seconds)
                assertEquals(200, http.get(URL, Bodies.Discard).status())
                assertEquals(2, w.dials.began.load())
                runCurrent()
                advanceTimeBy(1.minutes + 59.seconds)
                assertEquals(200, http.get(URL, Bodies.Discard).status())
                assertEquals(2, w.dials.began.load(), "two minutes after the second loss it is not asked yet")
                advanceTimeBy(2.seconds)
                // The server answers at last: HTTP/3 wins and the memory is cleared, so the next origin dial is QUIC's at once.
                w.dials.serverAnswers = true
                assertEquals(201, http.get(URL, Bodies.Discard).status())
                assertEquals(3, w.dials.began.load())
            }
        }

    @Test
    fun onlyHttp3IgnoresWhatWasLearnedAndAlwaysDials() =
        recordedTest {
            val w = World(this)
            w.dials.serverAnswers = false
            w.net.path(oneWay = 10.milliseconds)
            w.client { http ->
                assertEquals(200, http.get(URL, Bodies.Discard).status())
                runCurrent()
                assertEquals(1, w.dials.began.load())
            }
            w.dials.serverAnswers = true
            w.client(Versions.Only(com.ditchoom.http.HttpVersion.Http3)) { http ->
                assertEquals(201, http.get(URL, Bodies.Discard).status())
            }
            assertEquals(2, w.dials.began.load())
        }

    private companion object {
        const val HOST = "h.test"
        const val QUIC_PORT = 4433
        const val STREAMS = 16
        const val URL = "https://h.test/x"
    }
}
