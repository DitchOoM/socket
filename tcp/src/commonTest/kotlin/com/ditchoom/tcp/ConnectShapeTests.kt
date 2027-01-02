@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.writeText
import com.ditchoom.io.IoDsl
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.DialRoute
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OwnCodeThrew
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.SilentPhase
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Waited
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.Tls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * `TcpConnection.connect` and `TcpListener.bind` in both forms, on every platform with TCP: the block closes what it was
 * given however it ends, every dial failure is an Outcome, and a server handler that throws ends only its connection.
 *
 * The receiver of a block is marked [IoDsl], so an outer connection is out of reach in a nested block. This does
 * not compile ("'val port: Int' can't be called in this context by implicit receiver"):
 * ```
 * bindTcp(BindTo.Ephemeral) {
 *     serve { connectTcp(Dial("127.0.0.1", port)) { port } }  // port: the TcpListener's, two blocks out
 * }
 * ```
 */
class ConnectShapeTests {
    private fun tcp() = tcpAvailable()

    /** An echo server for [block]: each connection answers what it reads, once. */
    private suspend fun withEcho(block: suspend (port: Int) -> Unit) {
        val server = TcpListener.bindLoopback(0).orReturn { fail("not bound: $it") }
        try {
            kotlinx.coroutines.coroutineScope {
                val serving =
                    launch {
                        server.serve {
                            readString(deadline = 5.seconds).let { text -> write { writeText(text) } }.orThrow()
                        }
                    }
                try {
                    block(server.port.number)
                } finally {
                    serving.cancelAndJoin()
                }
            }
        } finally {
            server.stopAccepting()
        }
    }

    @Test
    fun theBlockFormRunsWithTheSocketAsReceiverAndClosesItOnReturn() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            withEcho { port ->
                var inside: TcpConnection? = null
                val answer =
                    connectTcp(Dial(LOOPBACK, port), ClientTls.Plaintext) {
                        inside = this
                        write { writeText("ping") }.orThrow()
                        readString(deadline = 5.seconds)
                    }.orReturn { fail("no connection: $it") }
                assertEquals("ping", answer)
                assertFalse(inside!!.life() == TcpConnectionLife.Open, "closed when the block returned")
            }
        }

    @Test
    fun theBlockFormClosesOnAThrowAndTheThrowReachesTheCaller() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            withEcho { port ->
                var inside: TcpConnection? = null
                val thrown =
                    assertFailsWith<IllegalStateException> {
                        connectTcp(Dial(LOOPBACK, port), ClientTls.Plaintext) {
                            inside = this
                            throw IllegalStateException("the block's own")
                        }.orReturn { fail("no connection: $it") }
                    }
                assertEquals("the block's own", thrown.message)
                assertFalse(inside!!.life() == TcpConnectionLife.Open, "closed when the block threw")
            }
        }

    @Test
    fun theBlockFormClosesOnCancel() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            withEcho { port ->
                val entered = CompletableDeferred<TcpConnection>()
                val job =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        connectTcp(Dial(LOOPBACK, port), ClientTls.Plaintext) {
                            entered.complete(this)
                            awaitCancellation()
                        }.orReturn { fail("no connection: $it") }
                    }
                val socket = entered.await()
                job.cancelAndJoin()
                assertFalse(socket.life() == TcpConnectionLife.Open, "closed when the block was cancelled")
            }
        }

    @Test
    fun aBlockThatReturnsAnEndIsASuccessNotTheDialsFailure() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            withEcho { port ->
                val ended: Outcome<End, Failure> = connectTcp(Dial(LOOPBACK, port), ClientTls.Plaintext) { End.PeerFinished }
                assertSame(End.PeerFinished, ended.fold({ it }, { fail("the dial did not fail: $it") }))
            }
        }

    @Test
    fun theLongLivedFormIsTheCallersToClose() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            withEcho { port ->
                val socket = TcpConnection.connect(Dial(LOOPBACK, port), ClientTls.Plaintext).orReturn { fail("no connection: $it") }
                try {
                    assertTrue(socket.life() == TcpConnectionLife.Open)
                    assertSame(Tls.None, socket.tls, "plaintext")
                    socket.write { writeText("long") }.orThrow()
                    assertEquals("long", socket.readString(deadline = 5.seconds))
                } finally {
                    socket.closeInBackground()
                }
                assertFalse(socket.life() == TcpConnectionLife.Open)
            }
        }

    @Test
    fun aRefusedDialIsUnreachableRefused() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            var ran = false
            val why = connectTcp(Dial(LOOPBACK, REFUSED_PORT), ClientTls.Plaintext) { ran = true }.fold({ fail("connected") }, { it })
            assertFalse(ran, "the block runs only on a connection")
            assertIs<NotOpened.TurnedAway.PortClosed>(why)
        }

    @Test
    fun aNameWithNoAddressIsUnreachableUnknownHost() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val config = TransportConfig.Default.leaked().withNameResolution(NameResolution.Via { Resolution.NoAddress(it) })
            assertIs<NotOpened.NameNotFound>(dialFailure("nowhere.example", 9, config))
        }

    /**
     * The shape, on the fake network in virtual time: a host that never answers ends the dial at its connect timeout as
     * NotOpened(Timeout.Connect), never as a cancellation and never as anything the outside network decides. That a real
     * engine enforces the limit is `ConnectTimeoutRealTests` (a destination on this machine that stays silent): JVM in `ConnectTimeoutRealTests`, Apple and Linux native in
     * `ConnectTimeoutRealNativeTests`. Node has none: it cannot bind a port without listening, and its listener accepts at once, so
     * no local destination stays silent there; its limit is the virtual-time row above plus Node's own timer in `NodeSocketClient`.
     */
    @Test
    fun aDialPastItsConnectTimeoutIsUnreachableNotACancellation() =
        runTest {
            val net = FakeNetwork(this)
            net.host(SILENT_HOST) { }
            net.noAnswer(SILENT_HOST)
            val started = testScheduler.currentTime
            val config = net.config(TransportConfig.Default.leaked().withConnectTimeout(1.seconds))
            val why =
                TcpConnection
                    .connect(Dial(SILENT_HOST, 9), ClientTls.Plaintext, TcpOptions.Default, config, Reach.Through(net))
                    .fold({ it.closeInBackground().let { fail("connected") } }, { it })
            val timeout = assertIs<NotOpened.NoAnswer.Silent>(why, "was $why")
            assertEquals(SilentPhase.Connect, timeout.phase)
            assertEquals(Waited.Of(1.seconds), timeout.waited)
            assertEquals(1000L, testScheduler.currentTime - started, "ended at the limit, in virtual time")
        }

    /** An engine whose connect ends in [thrown], with nobody having cancelled its caller. */
    private class EndsIn(
        private val thrown: () -> Throwable,
    ) : SocketNetwork {
        override fun allocateClient(
            config: TcpConfig,
            route: DialRoute,
        ): TcpClientEngine {
            val socket = FakeTcpConnection()
            return object : TcpClientEngine, TcpEngine by socket {
                override suspend fun open(to: Dial) = throw thrown()
            }
        }

        override fun allocateServer(config: TcpConfig): PlatformTcpListener = error("no server here")
    }

    /**
     * Every way to dial answers a connect that ended while its caller goes on: a cancellation the caller did not ask for would end its
     * coroutine without a word. A dial past its limit is the timeout; a cancel from inside the engine is told as the bug it is.
     */
    @Test
    fun noDialEndsAsACancelNobodyAskedFor() =
        runTest {
            val net = FakeNetwork(this)
            net.host(SILENT_HOST) { }
            net.noAnswer(SILENT_HOST)
            val config = net.config(TransportConfig.Default.leaked().withConnectTimeout(1.seconds))
            val to = Dial(SILENT_HOST, 9)
            val ways =
                mapOf<String, suspend (Reach) -> Failure>(
                    "connect" to { reach ->
                        TcpConnection
                            .connect(
                                to,
                                ClientTls.Plaintext,
                                TcpOptions.Default,
                                config,
                                reach,
                            ).fold({ fail("connected") }, { it })
                    },
                    "dialAhead" to { reach ->
                        TcpConnection
                            .dialAhead(
                                to,
                                config,
                                ClientTls.Plaintext,
                                TcpOptions.Default,
                                reach,
                            ).fold({ fail("connected") }, { it })
                    },
                )
            for ((way, dial) in ways) {
                val why = assertIs<NotOpened.NoAnswer.Silent>(dial(Reach.Through(net)), way)
                assertEquals(Waited.Of(1.seconds), why.waited, way)
                val inside = CancellationException("from inside")
                assertSame(inside, assertIs<OwnCodeThrew>(dial(Reach.Through(EndsIn { inside })), way).cause, way)
            }
        }

    @Test
    fun anUntrustedCertificateIsUntrusted() =
        runTestNoTimeSkipping {
            if (!tcp() || cannotCheckTlsChainHere(ConnectShapeTests::class)) return@runTestNoTimeSkipping
            val server = startAlpnTlsServer(ServerAlpn.Absent)
            try {
                val config =
                    TcpConfig.client(
                        TransportConfig.Default
                            .leaked()
                            .withConnectTimeout(10.seconds),
                        tls = TlsConfig.Default,
                    )
                assertTlsRefused(dialFailure(LOOPBACK, server.port, config))
            } finally {
                server.close()
            }
        }

    @Test
    fun aTlsConnectAnswersOnlyNegotiatedSockets() =
        runTestNoTimeSkipping {
            if (!tcp() || cannotStartNodeTlsServerHere(ConnectShapeTests::class)) return@runTestNoTimeSkipping
            val server = startAlpnTlsServer(ServerAlpn.Absent)
            try {
                val config =
                    TcpConfig.client(
                        TransportConfig.Default
                            .leaked()
                            .withConnectTimeout(10.seconds),
                        tls = TlsConfig.Insecure,
                    )
                val tls = connectTcp(Dial(LOOPBACK, server.port), config) { tls }.orReturn { fail("no connection: $it") }
                val negotiated = assertIs<Tls.Negotiated>(tls)
                assertEquals(ProtocolNegotiation.NotOffered, negotiated.alpn)
            } finally {
                server.close()
            }
        }

    @Test
    fun theBoundBlockUnbindsWhenItReturns() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val port = TcpListener.bindLoopback(0) { port }.orReturn { fail("not bound: $it") }
            val why =
                TcpConnection.connect(Dial(LOOPBACK, port), ClientTls.Plaintext).fold({
                    it.closeInBackground()
                    fail("still bound")
                }, { it })
            assertIs<NotOpened.TurnedAway.PortClosed>(why)
        }

    @Test
    fun aPortInUseOnEveryAddressIsNotBoundOnEveryAddress() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            assertSecondBindRefused(firstHost = null, secondHost = null)
        }

    @Test
    fun aPortInUseOnEveryAddressIsNotBoundOnLoopback() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            assertSecondBindRefused(firstHost = null, secondHost = LOOPBACK)
        }

    @Test
    fun aPortInUseOnLoopbackIsNotBoundOnEveryAddress() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            assertSecondBindRefused(firstHost = LOOPBACK, secondHost = null)
        }

    @Test
    fun aPortInUseOnLoopbackIsNotBoundOnLoopback() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            assertSecondBindRefused(firstHost = LOOPBACK, secondHost = LOOPBACK)
        }

    @Test
    fun aHandlerThatThrowsEndsOnlyItsOwnConnection() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            TcpListener
                .bindLoopback(0) {
                    val serving =
                        launch {
                            serve {
                                val line = readString(deadline = 5.seconds)
                                if (line == "throw") throw IllegalStateException("this handler's own")
                                write { writeText(line) }.orThrow()
                            }
                        }
                    // The thrower's connection closes: its client reads the end.
                    connectTcp(Dial(LOOPBACK, port), ClientTls.Plaintext) {
                        write { writeText("throw") }.orThrow()
                        assertIs<End>(read { fail("the server answered") }.fold({ it }, { it }))
                    }.orReturn { fail("no connection: $it") }
                    // The server goes on serving.
                    val echoed =
                        connectTcp(Dial(LOOPBACK, port), ClientTls.Plaintext) {
                            write { writeText("still here") }.orThrow()
                            readString(deadline = 5.seconds)
                        }
                    assertEquals("still here", echoed.orReturn { fail("no connection: $it") })
                    serving.cancelAndJoin()
                }.orReturn { fail("not bound: $it") }
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val SILENT_HOST = "silent.fake"
    }
}
