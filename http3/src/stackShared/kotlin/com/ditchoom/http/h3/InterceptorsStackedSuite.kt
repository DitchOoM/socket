@file:OptIn(
    com.ditchoom.http.InternalHttpApi::class,
    ExperimentalSansIoApi::class,
    InternalSocketApi::class,
    InternalQuicApi::class,
    ExperimentalAtomicApi::class,
    com.ditchoom.io.InternalIoApi::class,
)

package com.ditchoom.http.h3

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpBindingApi
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.Route
import com.ditchoom.http.client.http
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.Http3RequestIntercepted
import com.ditchoom.http.h3.webtransport.WebTransportLimits
import com.ditchoom.http.h3.webtransport.WebTransportRequest
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.withSession
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.DialAnswered
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.call.RetryPolicy
import com.ditchoom.sansio.call.retry
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.scaled
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Intercepted
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.webtransport.SessionNotOpened
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * `TransportConfig.withInterceptor` on every QUIC-borne entry point, over real loopback QUIC: the QUIC dial, a stream open, an
 * HTTP/3 request and a WebTransport session open each run through the config's interceptors once, never per packet or frame;
 * HTTP/3's own streams (control, QPACK) run through none; an interceptor's answer is the call's answer; what it repeats shows
 * in the observer's facts.
 */
abstract class InterceptorsStackedSuite : Http3LoopbackHarness() {
    /** Notes the call it wraps and lets it run. */
    private class Probe : Interceptor {
        val calls = ArrayList<String>()

        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            calls += call.toString()
            return attempt.run()
        }

        fun count(kind: String): Int = calls.count { it.startsWith("$kind(") }
    }

    /** Answers a failure of its own for the calls of [kind] and lets every other call run. */
    private class Breaks(
        private val kind: String,
    ) : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> = if (call.toString().startsWith("$kind(")) CallResult.failed(Busy(BusyKind.Queue)) else attempt.run()
    }

    /** Runs the calls of [kind] twice and answers the second; the first answer's response is released through [release]. */
    private class Twice(
        private val kind: String,
        private val release: (Any?) -> Unit,
    ) : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            if (!call.toString().startsWith("$kind(")) return attempt.run()
            attempt.run().fold({ release(it) }, { })
            return attempt.run()
        }
    }

    private val on = WebTransportUse.On(WebTransportLimits.Default.withSessions(4u))

    private suspend fun <T> http3(
        config: TransportConfig,
        requests: AtomicInt = AtomicInt(0),
        block: suspend com.ditchoom.http.h3.client.Http3Connection.() -> T,
    ): T =
        bindHttp3(
            port = 0,
            tlsConfig = testTlsConfig(),
            quicOptions = serverQuicOptions,
            connectionOptions = connectionOptions,
            webTransport = on,
            onWebTransport = { offer -> offer.accept { awaitEnd() } },
            onRequest = {
                requests.fetchAndIncrement()
                respond(h3Head(Status(404)))
            },
        ) {
            connectHttp3("localhost", port.number, clientQuicOptions, config, 15.seconds.scaled, webTransport = on, block = block)
        }

    @Test
    fun aQuicDialAndAStreamOpenRunThroughTheInterceptorOnceEach() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val probe = Probe()
                val config = connectionOptions.withInterceptor(probe)
                withLoopbackQuicServer(0, testTlsConfig(), serverQuicOptions) {
                    val serving = launch { connections { awaitEnd() } }
                    connectQuic(
                        Quiche,
                        Dial("localhost", port),
                        com.ditchoom.http.h3.client.H3,
                        clientQuicOptions,
                        config.withConnectTimeout(15.seconds.scaled),
                    ) {
                        openStream { }.fold({ }, { fail("no stream: $it") })
                    }.orReturn { fail("not connected: $it") }
                    serving.cancel()
                }
                assertEquals(1, probe.count("Dial"), "${probe.calls}")
                assertEquals(1, probe.count("StreamOpen"), "${probe.calls}")
            }
        }

    @Test
    fun aStreamOpenAnInterceptorAnswersFailsWithItsFailureAndOpensNothing() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val config = connectionOptions.withInterceptor(Breaks("StreamOpen"))
                withLoopbackQuicServer(0, testTlsConfig(), serverQuicOptions) {
                    val serving = launch { connections { awaitEnd() } }
                    val opened =
                        connectQuic(
                            Quiche,
                            Dial("localhost", port),
                            com.ditchoom.http.h3.client.H3,
                            clientQuicOptions,
                            config.withConnectTimeout(15.seconds.scaled),
                        ) {
                            open()
                        }.orReturn { fail("not connected: $it") }
                    val why = opened.fold({ fail("a stream opened") }, { it })
                    assertEquals(BusyKind.Queue, assertIs<Busy>(assertIs<StreamNotOpened.Intercepted>(why).failure).what)
                    serving.cancel()
                }
            }
        }

    @Test
    fun retryRepeatsADialThatFindsNoServer() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val inner = Probe()
                val config =
                    connectionOptions
                        .withConnectTimeout(300.milliseconds.scaled)
                        .withInterceptor(inner)
                        .withInterceptor(
                            retry(
                                RetryPolicy.Default
                                    .withAttempts(2)
                                    .withBackoff(1.milliseconds, 2.milliseconds)
                                    .withJitter(0.0),
                                connectionOptions.clocks.monotonic,
                            ),
                        )
                val gone = withLoopbackQuicServer(0, testTlsConfig(), serverQuicOptions) { port }
                val why =
                    connectionScope {
                        connectQuic(Quiche, Dial("localhost", gone), com.ditchoom.http.h3.client.H3, clientQuicOptions, config)
                            .fold({ fail("connected to nothing") }, { it })
                    }
                assertIs<NotOpened>(why, "was $why")
                assertEquals(2, inner.count("Dial"), "${inner.calls}")
            }
        }

    @Test
    fun anHttp3RequestRunsThroughTheInterceptorOnceAndItsOwnStreamsRunThroughNone() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val probe = Probe()
                http3(connectionOptions.withInterceptor(probe)) {
                    val response =
                        request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/stack")))
                    try {
                        assertEquals(404, response.status.code)
                    } finally {
                        response.close()
                    }
                }
                assertEquals(1, probe.count("Dial"), "${probe.calls}")
                assertEquals(1, probe.count("Request"), "${probe.calls}")
                assertEquals(0, probe.count("StreamOpen"), "the control and QPACK streams are HTTP/3's own: ${probe.calls}")
            }
        }

    @Test
    fun anHttp3RequestAnInterceptorAnswersThrowsItsFailureAndSendsNothing() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val seen = AtomicInt(0)
                http3(connectionOptions.withInterceptor(Breaks("Request")), seen) {
                    val thrown =
                        assertFailsWith<Http3RequestIntercepted> {
                            request(
                                Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/")),
                            )
                        }
                    assertEquals(BusyKind.Queue, assertIs<Busy>(thrown.failure).what)
                }
                assertEquals(0, seen.load(), "the server never saw it")
            }
        }

    @Test
    fun anInterceptorThatRunsARequestTwiceSendsTwoAndTheObserverTellsBoth() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val seen = AtomicInt(0)
                val facts = Channel<Observed>(Channel.UNLIMITED)
                val twice = Twice("Request") { (it as? com.ditchoom.http.h3.client.Http3Response)?.close() }
                val config = connectionOptions.observe(AllLayers.Info, Observer { facts.trySend(it) }).withInterceptor(twice)
                http3(config, seen) {
                    val response =
                        request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/stack")))
                    response.close()
                }
                assertEquals(2, seen.load(), "the server answered two requests")
                var started = 0
                withTimeout(20.seconds.scaled) { while (started < 2) if (facts.receive() is RequestStarted) started++ }
            }
        }

    @Test
    fun aWebTransportSessionOpenRunsThroughTheInterceptorOnce() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val probe = Probe()
                http3(connectionOptions.withInterceptor(probe)) {
                    withSession(WebTransportRequest(Authority("localhost"), "/wt")) { }.fold({ }, { fail("no session: $it") })
                }
                assertEquals(1, probe.count("SessionOpen"), "${probe.calls}")
                assertEquals(0, probe.count("StreamOpen"), "${probe.calls}")
            }
        }

    @Test
    fun aWebTransportSessionAnInterceptorAnswersIsRefusedWithItsFailure() =
        runHttp3LoopbackTest {
            wrapTestBody {
                http3(connectionOptions.withInterceptor(Breaks("SessionOpen"))) {
                    val refused =
                        withSession(
                            WebTransportRequest(Authority("localhost"), "/wt"),
                        ) { }.fold({ fail("the interceptor let it through") }, { it })
                    // An open an interceptor of the app stopped is no connection, and the interceptor's own failure stands in it whole.
                    val stopped = assertIs<Intercepted>(assertIs<SessionNotOpened.NoConnection>(refused).why)
                    assertEquals(BusyKind.Queue, assertIs<Busy>(stopped.why).what)
                }
            }
        }

    private fun String.asBuffer() = BufferFactory.Default.wrap(encodeToByteArray())

    /** A TCP server that reads one HTTP/1.1 request head and answers `ok`. */
    private suspend fun <T> withHttp1Server(block: suspend (port: Int) -> T): T {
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
            return coroutineScope {
                val serving =
                    launch(Dispatchers.Default) {
                        server.serve {
                            val head = StringBuilder()
                            while (!head.endsWith("\r\n\r\n")) head.append(read { readString() }.orReturn { return@serve })
                            write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".asBuffer()).orReturn { return@serve }
                        }
                    }
                block(server.port.number).also { serving.cancelAndJoin() }
            }
        } finally {
            server.stopAccepting()
        }
    }

    @OptIn(HttpBindingApi::class)
    @Test
    fun anHttp1CallRunsThroughTheClientsInterceptorAndItsDialThroughTheConfigs() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val dial = Probe()
                val call = Probe()
                withHttp1Server { port ->
                    val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
                    val http =
                        owner
                            .http(
                                TcpConnection.transport(
                                    Dial("127.0.0.1", port),
                                    ClientTls.Plaintext,
                                    config = TransportConfig.Default.withInterceptor(dial),
                                ),
                                Origin.Http("127.0.0.1", port),
                            ).intercept(call)
                    try {
                        val answer = http.call(Route(Method.Get, ReplaySafety.Safe)) { path("/") }.read(Bodies.Text)
                        assertEquals("ok", answer.orReturn { fail("no response: $it") })
                    } finally {
                        owner.shutdown(Shutdown.Immediate)
                    }
                }
                assertEquals(1, dial.count("Dial"), "${dial.calls}")
                assertEquals(1, call.calls.size, "${call.calls}")
            }
        }

    @OptIn(HttpBindingApi::class, RecordsRealBytes::class)
    @Test
    fun aDialAnInterceptorFailedIsInTheReplayRecordingAsTheDialsAnswerAndTheInterceptorIsNotPartOfIt() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val recorder: Recorder<FromStart> = Recorder(1.MiB, WhenFull.Stop)
                val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
                val http =
                    owner.http(
                        TcpConnection.transport(
                            Dial("127.0.0.1", 1),
                            ClientTls.Plaintext,
                            config = TransportConfig.Default.withInterceptor(Breaks("Dial")),
                        ),
                        Origin.Http("127.0.0.1"),
                        settings = HttpSettings.Default.withReplay(recorder),
                    )
                try {
                    val answer = http.call(Route(Method.Get, ReplaySafety.Safe)) { path("/") }.read(Bodies.Text)
                    assertTrue(answer.fold({ false }, { true }), "the call answered a failure")
                } finally {
                    owner.shutdown(Shutdown.Immediate)
                }
                val answers =
                    recorder
                        .recording()
                        .all
                        .map { it.fact }
                        .filterIsInstance<DialAnswered>()
                assertTrue(answers.isNotEmpty(), "the dial's answer is in the recording")
                for (dialled in answers) assertEquals(BusyKind.Queue, assertIs<Busy>(assertIs<Intercepted>(dialled.end).why).what)
                recorder.release()
            }
        }

    @Test
    fun noInterceptorIsTheDefaultAndChangesNothing() {
        assertEquals(emptyList(), connectionOptions.interceptors)
    }
}
