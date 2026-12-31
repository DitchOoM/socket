@file:OptIn(
    com.ditchoom.io.ExperimentalIoApi::class,
    ExperimentalSansIoApi::class,
    InternalSocketApi::class,
    InternalQuicApi::class,
    InternalIoApi::class,
)

package com.ditchoom.http.h3

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h3.client.H3
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.Http3Response
import com.ditchoom.http.h3.client.PushedStream
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.http.h3.webtransport.Http3WebTransportSession
import com.ditchoom.http.h3.webtransport.WebTransportRequest
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.headersOf
import com.ditchoom.http.h3.webtransport.wireOf
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.testkit.OpenCase
import com.ditchoom.io.testkit.cancelledAtEveryStep
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.MigrationSupport
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCandidateRace
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The opens of HTTP/3 and of the QUIC connection below it, cancelled at every step they take: a connection, a stream, a session or a
 * response is its caller's, who gives it back, or was given back by the open.
 */
class OpensLeaveNothingTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    /** A server on one scripted connection, which answers each stream the client opens with [ANSWER], a piece every few milliseconds. */
    @OptIn(InternalSocketApi::class)
    private class World(
        private val test: TestScope,
        private val on: CoroutineDispatcher,
        interceptor: Interceptor,
    ) : QuicEngine {
        val peers = List(STREAMS) { ConnectStreamPeer() }
        private val bidi = ArrayDeque<QuicStream>(peers.mapIndexed { i, peer -> FakeStream(i * 4L, peer) })
        private val control = PushedStream().also { it.push(listOf(Http3StreamType.CONTROL.toInt()) + wireOf(SETTINGS)) }
        private val connection: FakeQuicConnection =
            FakeQuicConnection(
                ArrayDeque(uniSinks(*clientUniIds)),
                incoming =
                    flow<QuicIncomingStream> {
                        emit(peerStream(3, control))
                        // A closed connection brings no more streams, and nothing more on those it has.
                        closed().await()
                        control.finish()
                    },
                bidi = bidi,
                datagrams = FakeDatagrams(),
                dispatcher = on,
            )

        private fun closed() = connection.closeErrorCode

        val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
        val config =
            TransportConfig.Default
                .leaked()
                .withEndWork(on)
                .withInterceptor(interceptor)
        private var made = 0

        fun answers() {
            test.backgroundScope
                .launch(on) {
                    for (piece in ANSWER) {
                        delay(GAP * 2)
                        for (peer in peers) peer.send(piece)
                    }
                }.let { }
        }

        override val peerCertificates: PeerCertificateSupport get() = PeerCertificateSupport.Unavailable
        override val migration: MigrationSupport get() = MigrationSupport.Unavailable

        override suspend fun connect(
            to: Dial,
            options: QuicClientOptions,
            transport: TransportConfig,
            timeout: Duration,
        ): QuicConnect<QuicConnection> {
            delay(GAP)
            made++
            return QuicConnect.Connected(connection, QuicCandidateRace.Unopposed(SocketAddress(IpAddress("10.0.0.1"), Port(443))))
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

        suspend fun http3(): Http3Connection =
            owner
                .connectHttp3(this, ORIGIN, config = config, webTransport = WebTransportUse.On())
                .getOrElse { throw AssertionError("$it") }

        /** The streams the client opened and neither side of which it ended. */
        fun streamsLeftOpen(): List<String> =
            peers
                .take(STREAMS - bidi.size)
                .filter { peer -> peer.did.none { it is EndpointDid.Reset || it is EndpointDid.Stopped } }
                .map { "a stream (${it.did.size} writes)" }

        fun sessionsLeftOpen(): List<String> =
            peers
                .take(STREAMS - bidi.size)
                .filter { peer ->
                    peer.did.none { it is EndpointDid.Reset || it is EndpointDid.Finished || it is EndpointDid.Wrote && it.fin }
                }.map { "a session (${it.did.size} writes)" }

        /** The streams of which the client reset or stopped one end more than once. */
        fun streamsEndedTwice(): List<String> =
            peers
                .take(STREAMS - bidi.size)
                .filter { peer -> peer.did.count { it is EndpointDid.Reset } > 1 || peer.did.count { it is EndpointDid.Stopped } > 1 }
                .map { "a stream" }

        fun connectionsClosedTwice(): List<String> = if (connection.closes > 1) listOf("a connection") else emptyList()

        /** The connections the engine made and nobody closed. */
        fun connectionsLeftOpen(): List<String> = List(made - if (connection.closeErrorCode.isCompleted) 1 else 0) { "a connection" }
    }

    /** Goes on after the open it wraps succeeded: waits, and opens once more. */
    private object OpensAgain : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            if (call.toString().startsWith("Dial(")) return attempt.run()
            attempt.run().let { }
            delay(GAP)
            return attempt.run().also { delay(GAP) }
        }
    }

    private object PassesOn : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> = attempt.run()
    }

    @Test
    fun anHttp3Connection() =
        recordedTest {
            val steps =
                cancelledAtEveryStep { on ->
                    val world = World(this, on, PassesOn)
                    object : OpenCase<Outcome<Http3Connection, Failure>> {
                        override suspend fun open() = world.owner.connectHttp3(world, ORIGIN, config = world.config)

                        override suspend fun close(opened: Outcome<Http3Connection, Failure>) = opened.fold({ it.close().let { } }, { })

                        override fun leftOpen() = world.connectionsLeftOpen()

                        override fun endedTwice() = world.connectionsClosedTwice()
                    }
                }
            assertTrue(steps > 1, "$steps steps")
        }

    @Test
    fun aStreamThroughAnInterceptorThatOpensAgain() =
        recordedTest {
            val steps =
                cancelledAtEveryStep { on ->
                    val world = World(this, on, OpensAgain)
                    val connection =
                        world.owner.connectQuic(world, ORIGIN.dial, H3, config = world.config).getOrElse { throw AssertionError("$it") }
                    object : OpenCase<Outcome<QuicStream, StreamNotOpened>> {
                        override suspend fun open() = connection.open(Deadline.UntilClosed)

                        override suspend fun close(opened: Outcome<QuicStream, StreamNotOpened>) =
                            opened.fold({
                                it.reset(QuicAppErrorCode(0))
                                it.stop(QuicAppErrorCode(0))
                            }, { })

                        override fun leftOpen() = world.streamsLeftOpen()

                        override fun endedTwice() = world.streamsEndedTwice()
                    }
                }
            assertTrue(steps > 1, "$steps steps")
        }

    private suspend fun TestScope.responses(interceptor: Interceptor): Int =
        cancelledAtEveryStep { on ->
            val world = World(this, on, interceptor)
            val http3 = world.http3()
            world.answers()
            object : OpenCase<Http3Response> {
                override suspend fun open() = http3.request(Http3Request(Method.Get, Authority("h.test"), RequestTarget("/")))

                override suspend fun close(opened: Http3Response) = opened.cancel()

                override fun leftOpen() = world.streamsLeftOpen()

                override fun endedTwice() = world.streamsEndedTwice()
            }
        }

    @Test
    fun aResponse() =
        recordedTest {
            val steps = responses(PassesOn)
            assertTrue(steps > 2, "$steps steps")
        }

    @Test
    fun aResponseThroughAnInterceptorThatAsksAgain() =
        recordedTest {
            val steps = responses(OpensAgain)
            assertTrue(steps > 4, "$steps steps")
        }

    private suspend fun TestScope.sessions(interceptor: Interceptor): Int =
        cancelledAtEveryStep { on ->
            val world = World(this, on, interceptor)
            val http3 = world.http3()
            world.answers()
            object : OpenCase<Outcome<Http3WebTransportSession, Failure>> {
                override suspend fun open() = http3.connectWebTransport(WebTransportRequest(Authority("h.test"), "/a"))

                override suspend fun close(opened: Outcome<Http3WebTransportSession, Failure>) {
                    opened.fold({ it.close().let { } }, { })
                }

                override fun leftOpen() = world.sessionsLeftOpen()

                override fun endedTwice() = world.streamsEndedTwice()
            }
        }

    @Test
    fun aSession() =
        recordedTest {
            val steps = sessions(PassesOn)
            assertTrue(steps > 2, "$steps steps")
        }

    @Test
    fun aSessionThroughAnInterceptorThatConnectsAgain() =
        recordedTest {
            val steps = sessions(OpensAgain)
            assertTrue(steps > 4, "$steps steps")
        }

    private companion object {
        const val STREAMS = 4
        val GAP = 3.milliseconds
        val ORIGIN = Origin.Https("h.test", 443)
        val SETTINGS =
            Http3Frame.Settings(
                listOf(
                    Http3Setting(Http3SettingId.ENABLE_CONNECT_PROTOCOL, 1L),
                    Http3Setting(Http3SettingId.H3_DATAGRAM, 1L),
                    Http3Setting(Http3SettingId.WEBTRANSPORT_MAX_SESSIONS, 4L),
                ),
            )

        /** A response head in two pieces, cut inside its field section. */
        val ANSWER = wireOf(headersOf(":status" to "200", "server" to "scripted")).let { listOf(it.take(5), it.drop(5)) }
    }
}
