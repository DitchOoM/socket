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
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.Silent
import com.ditchoom.http.SilentWait
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.HttpSettings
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
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.tcp.Reach
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What `SlowTransferContract` says of HTTP/1.1 and HTTP/2, over HTTP/3: a large transfer that is still moving is not silent, however it was
 * handed over, and one the peer stops taking ends a limit after the last byte it took. On the test's virtual clock.
 */
class Http3SlowTransferTest {
    /** One connection with one stream: what the client sends goes at [pace], and [answer] scripts the server once the request is whole. */
    @OptIn(InternalSocketApi::class)
    private class OneStream(
        private val test: TestScope,
        private val pace: suspend (Int) -> Unit,
        private val answer: suspend PushedStream.() -> Unit,
    ) : QuicEngine {
        override val peerCertificates: PeerCertificateSupport get() = PeerCertificateSupport.Unavailable
        override val migration: MigrationSupport get() = MigrationSupport.Unavailable

        override suspend fun connect(
            to: Dial,
            options: QuicClientOptions,
            transport: TransportConfig,
            timeout: Duration,
        ): QuicConnect<QuicConnection> {
            val wire = PushedStream()
            val stream = FakeStream(0, wire)
            stream.send.pace = pace
            test.backgroundScope.launch {
                wire.sendingOver.await()
                wire.answer()
            }
            return QuicConnect.Connected(
                FakeQuicConnection(
                    ArrayDeque(uniSinks(*clientUniIds)),
                    incoming =
                        flow {
                            emit(H3Wire.control(3))
                            awaitCancellation()
                        },
                    bidi = ArrayDeque(listOf<QuicStream>(stream)),
                    dispatcher = StandardTestDispatcher(test.testScheduler),
                ),
                QuicCandidateRace.Unopposed(SocketAddress(IpAddress("192.0.2.1"), Port(443))),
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
    }

    private class Ran(
        val result: HttpResult<Int>,
        val took: Duration,
    )

    private suspend fun TestScope.run(
        request: HttpRequest,
        pace: suspend (Int) -> Unit = {},
        answer: suspend PushedStream.() -> Unit = {
            push(H3Wire.headers(":status" to "200"))
            finish()
        },
    ): Ran {
        val net = FakeNetwork(this)
        val engine = OneStream(this, pace, answer)
        return connectionScope(net.config().leaked()) {
            val http =
                httpClientOn(
                    HttpSettings.Default
                        .withConnector(
                            Http3Connector(this, engine, QuicClientOptions.Default),
                        ).withVersions(Versions.Only(HttpVersion.Http3)),
                    Reach.Through(net),
                )
            try {
                val began = testScheduler.currentTime
                val result =
                    http.send(request) {
                        var got = 0
                        body
                            .readEach {
                                got += remaining
                                skip()
                            }.let { }
                        got
                    }
                Ran(result, (testScheduler.currentTime - began).milliseconds)
            } finally {
                http.shutdown(Shutdown.Immediate).let { }
            }
        }
    }

    private fun whole(size: Int): HttpRequest =
        HttpRequest.of(Method.Post, URL).withContent(HttpContent.of(Bodies.PlainText, "x".repeat(size)))

    private fun Ran.assertWent(longerThan: Duration) {
        assertIs<HttpResult.Success<*>>(result, "after $took: $result")
        assertTrue(took > longerThan, "it took $took: the row says nothing about the limit")
    }

    private fun Ran.assertSilent(wait: SilentWait) =
        assertEquals(wait, assertIs<Silent>(assertIs<HttpResult.NoResponse>(result, "after $took: $result").why).wait)

    private val steady: suspend (Int) -> Unit = { delay(1.seconds * (it / 200_000.0)) }

    @Test
    fun fiveMegabytesInOneBufferOverASlowSteadyLinkArrive() =
        recordedTest { run(whole(FIVE_MB), steady).assertWent(longerThan = 20.seconds) }

    @Test
    fun fiveMegabytesInOneWriteOfAStreamedBodyArrive() =
        recordedTest {
            val streamed =
                HttpRequest.of(Method.Post, URL).withContent(
                    HttpContent.streamed(
                        "text/plain",
                        TransferTotal.Known(FIVE_MB.bytes),
                    ) { write { writeText("x".repeat(FIVE_MB)) }.let { } },
                )
            run(streamed, steady).assertWent(longerThan = 20.seconds)
        }

    @Test
    fun aPeerThatGrantsSixtyFourKibibytesEverySixSecondsIsNotSilent() =
        recordedTest {
            var room = GRANT
            val granted: suspend (Int) -> Unit = {
                room -= it
                while (room < 0) {
                    delay(6.seconds)
                    room += GRANT
                }
            }
            run(whole(ONE_MB), granted).assertWent(longerThan = 60.seconds)
        }

    @Test
    fun aPeerThatStopsTakingEndsTheCallALimitAfterItsLastByte() =
        recordedTest {
            var taken = 0
            val stops: suspend (Int) -> Unit = {
                delay(100.milliseconds)
                taken += it
                if (taken > ONE_MB) awaitCancellation()
            }
            val ran = run(whole(FIVE_MB), stops)
            ran.assertSilent(SilentWait.Upload)
            assertTrue(ran.took > 15.seconds && ran.took < 18.seconds, "about 6 s of sending and the limit: ${ran.took}")
        }

    @Test
    fun aServerThatTookEverythingAndSaysNothingEndsTheCallALimitAfterTheLastByte() =
        recordedTest {
            val ran = run(whole(FIVE_MB), steady) { awaitCancellation() }
            ran.assertSilent(SilentWait.Head)
            assertTrue(ran.took >= 35.seconds && ran.took < 36.seconds, "25 s of sending and the limit: ${ran.took}")
        }

    @Test
    fun fiveMegabytesInOneFrameDownASlowSteadyLinkArrive() =
        recordedTest {
            val ran =
                run(HttpRequest.of(Method.Get, URL)) {
                    push(H3Wire.headers(":status" to "200"))
                    push(DATA_HEAD)
                    val chunk = List(CHUNK) { 'y'.code }
                    repeat(FIVE_MB / CHUNK) {
                        delay(80.milliseconds)
                        push(chunk)
                    }
                    finish()
                }
            ran.assertWent(longerThan = 15.seconds)
            assertEquals(FIVE_MB, (ran.result as HttpResult.Success).value)
        }

    private companion object {
        const val URL = "https://slow.test/x"
        const val FIVE_MB = 5_000_000
        const val ONE_MB = 1_000_000
        const val GRANT = 64 * 1024
        const val CHUNK = 20_000

        /** RFC 9114 §7.2.1: a DATA frame's type, and its length as a varint of four bytes. */
        val DATA_HEAD = listOf(0x00, 0x80 or (FIVE_MB shr 24), FIVE_MB shr 16 and 0xFF, FIVE_MB shr 8 and 0xFF, FIVE_MB and 0xFF)
    }
}
