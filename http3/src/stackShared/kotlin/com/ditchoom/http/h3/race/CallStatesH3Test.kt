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
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Versions
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.httpClientOn
import com.ditchoom.http.client.whole.OneStreamAtATime
import com.ditchoom.http.client.whole.StreamStatesSuite
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.client.Http3Connector
import com.ditchoom.http.h3.client.PushedStream
import com.ditchoom.http.h3.clientUniIds
import com.ditchoom.http.h3.peerStream
import com.ditchoom.http.h3.uniSinks
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.MigrationSupport
import com.ditchoom.quic.QuicCandidateRace
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.tcp.Reach
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.time.Duration

/** The table of a call's states on HTTP/3: a server that gives credit for one stream, and for the next when that is over. */
class CallStatesH3Test : StreamStatesSuite() {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    override fun served(
        settings: (HttpSettings) -> HttpSettings,
        script: suspend Told.() -> Unit,
    ): TestResult =
        recordedTest {
            val server = Dialled(this)
            connectionScope(FakeNetwork(this).config().leaked()) {
                val http =
                    httpClientOn(
                        settings(
                            HttpSettings.Default
                                .withConnector(Http3Connector(this, server, QuicClientOptions.Default))
                                .withVersions(Versions.Only(HttpVersion.Http3))
                                .withDispatcher(StandardTestDispatcher(testScheduler)),
                        ),
                        Reach.Through(FakeNetwork(this@recordedTest)),
                    )
                try {
                    Told(this@recordedTest, Http3(this@recordedTest, http, server)).script()
                } finally {
                    server.connections.forEach { it.ends() }
                    http.shutdown(Shutdown.Immediate).let { }
                }
            }
            runCurrent()
        }

    /** One connection of the client, whose streams the test answers one after the other. */
    private class Link(
        test: TestScope,
        transport: TransportConfig,
    ) {
        private val over = CompletableDeferred<Unit>()
        private val control = PushedStream().also { it.push(listOf(0) + H3Wire.frame(Http3Frame.Settings(emptyList()))) }
        val wires = List(8) { PushedStream() }
        val quic =
            FakeQuicConnection(
                ArrayDeque(uniSinks(*clientUniIds)),
                incoming =
                    flow {
                        emit(peerStream(3, control))
                        over.await()
                    },
                bidi = ArrayDeque(wires.mapIndexed<PushedStream, QuicStream> { i, wire -> FakeStream(4L * i, wire) }),
                bufferFactory = transport.bufferFactory,
                dispatcher = StandardTestDispatcher(test.testScheduler),
            ).also { it.limitBidiStreamsTo(1) }

        /** The stream of the newest request: they are opened in order. */
        fun newest(): PushedStream = wires.last { it.written.isNotEmpty() }

        /** The connection is over: its streams end, and the peer opens no more. */
        fun ends() {
            for (wire in wires) wire.lose()
            control.lose()
            over.complete(Unit).let { }
        }
    }

    @OptIn(InternalSocketApi::class)
    private class Dialled(
        private val test: TestScope,
    ) : QuicEngine {
        val connections = ArrayList<Link>()
        val dials = ArrayDeque<CompletableDeferred<Unit>>()

        override val peerCertificates: PeerCertificateSupport get() = PeerCertificateSupport.Unavailable
        override val migration: MigrationSupport get() = MigrationSupport.Unavailable

        override suspend fun connect(
            to: Dial,
            options: QuicClientOptions,
            transport: TransportConfig,
            timeout: Duration,
        ): QuicConnect<QuicConnection> {
            val up = CompletableDeferred<Unit>()
            dials.addLast(up)
            up.await()
            val link = Link(test, transport)
            connections.add(link)
            return QuicConnect.Connected(link.quic, QuicCandidateRace.Unopposed(SocketAddress(IpAddress("192.0.2.1"), Port(443))))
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
    }

    private class Http3(
        private val test: TestScope,
        override val http: HttpClient,
        private val server: Dialled,
    ) : OneStreamAtATime {
        override val url: String = "https://origin.example/x"
        override val version: HttpVersion get() = HttpVersion.Http3
        private val link: Link get() = server.connections.last()

        override fun pass(time: Duration) {
            test.advanceTimeBy(time)
            test.runCurrent()
        }

        override fun comesUp() {
            server.dials
                .removeFirst()
                .complete(Unit)
                .let { }
            test.runCurrent()
        }

        override fun head(
            status: Int,
            length: Int,
            fields: List<Pair<String, String>>,
        ) = link.newest().push(H3Wire.headers(":status" to "$status", *(fields + ("content-length" to "$length")).toTypedArray()))

        override fun piece(
            text: String,
            isLast: Boolean,
        ) {
            if (text.isNotEmpty()) link.newest().push(H3Wire.data(text))
            if (!isLast) return
            link.newest().finish()
            link.quic.grantBidiStream()
        }

        override fun lastPieceAndNoMoreStreams(text: String) {
            link.newest().push(H3Wire.data(text))
            link.newest().finish()
        }

        override fun dies() = link.ends()
    }
}
