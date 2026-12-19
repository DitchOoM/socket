@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.buffer.writeText
import com.ditchoom.io.IoDsl
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.readString
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.Tls
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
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
    private fun tcp() = networkCapabilities().transports.contains(TransportKind.TCP)

    /** An echo server for [block]: each connection answers what it reads, once. */
    private suspend fun withEcho(block: suspend (port: Int) -> Unit) {
        val server = TcpListener.bindLoopback(0).orReturn { fail("not bound: $it") }
        try {
            kotlinx.coroutines.coroutineScope {
                val serving =
                    launch {
                        server.serve {
                            write {
                                writeText(
                                    readString(deadline = 5.seconds),
                                )
                            }.getOrElse { error("not written: $it") }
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
                    connectTcp(Dial(LOOPBACK, port)) {
                        inside = this
                        write { writeText("ping") }.getOrElse { error("not written: $it") }
                        readString(deadline = 5.seconds)
                    }.orReturn { fail("no connection: $it") }
                assertEquals("ping", answer)
                assertFalse(inside!!.isOpen, "closed when the block returned")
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
                        connectTcp(Dial(LOOPBACK, port)) {
                            inside = this
                            throw IllegalStateException("the block's own")
                        }.orReturn { fail("no connection: $it") }
                    }
                assertEquals("the block's own", thrown.message)
                assertFalse(inside!!.isOpen, "closed when the block threw")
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
                        connectTcp(Dial(LOOPBACK, port)) {
                            entered.complete(this)
                            awaitCancellation()
                        }.orReturn { fail("no connection: $it") }
                    }
                val socket = entered.await()
                job.cancelAndJoin()
                assertFalse(socket.isOpen, "closed when the block was cancelled")
            }
        }

    @Test
    fun aBlockThatReturnsAnEndIsASuccessNotTheDialsFailure() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            withEcho { port ->
                val ended: Outcome<End> = connectTcp(Dial(LOOPBACK, port)) { End.PeerFinished }
                assertSame(End.PeerFinished, ended.fold({ it }, { fail("the dial did not fail: $it") }))
            }
        }

    @Test
    fun theLongLivedFormIsTheCallersToClose() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            withEcho { port ->
                val socket = TcpConnection.connect(Dial(LOOPBACK, port)).orReturn { fail("no connection: $it") }
                try {
                    assertTrue(socket.isOpen)
                    assertSame(Tls.None, socket.tls, "plaintext")
                    socket.write { writeText("long") }.getOrElse { error("not written: $it") }
                    assertEquals("long", socket.readString(deadline = 5.seconds))
                } finally {
                    socket.close()
                }
                assertFalse(socket.isOpen)
            }
        }

    @Test
    fun aRefusedDialIsUnreachableRefused() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            var ran = false
            val why = connectTcp(Dial(LOOPBACK, REFUSED_PORT)) { ran = true }.fold({ fail("connected") }, { it })
            assertFalse(ran, "the block runs only on a connection")
            assertEquals(ConnectionFailureReason.Refused, assertIs<Unreachable>(why).why)
        }

    @Test
    fun aNameWithNoAddressIsUnreachableUnknownHost() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val config = TransportConfig.Default.leaked().withNameResolution(NameResolution.Via { Resolution.NoAddress(it) })
            assertEquals(ConnectionFailureReason.UnknownHost, assertIs<Unreachable>(dialFailure("nowhere.example", 9, config)).why)
        }

    @Test
    fun aDialPastItsConnectTimeoutIsUnreachableNotACancellation() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            if (!tcp()) return@runTestNoTimeSkipping
            // TEST-NET-1 (RFC 5737): nothing answers, or the first hop says there is no route.
            val config =
                TransportConfig.Default
                    .leaked()
                    .withConnectTimeout(1.seconds)
                    .withNameResolution(NameResolution.Via { Resolution.Resolved(listOf(IpAddress("192.0.2.1"))) })
            val why = assertIs<Unreachable>(dialFailure("blackhole.example", 9, config))
            assertTrue(
                why.why == ConnectionFailureReason.Timeout ||
                    why.why == ConnectionFailureReason.HostUnreachable ||
                    why.why == ConnectionFailureReason.NetworkUnreachable,
                "$why",
            )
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
                TcpConnection.connect(Dial(LOOPBACK, port)).fold({
                    it.close()
                    fail("still bound")
                }, { it })
            assertEquals(ConnectionFailureReason.Refused, assertIs<Unreachable>(why).why)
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
                                write { writeText(line) }.getOrElse { error("not written: $it") }
                            }
                        }
                    // The thrower's connection closes: its client reads the end.
                    connectTcp(Dial(LOOPBACK, port)) {
                        write { writeText("throw") }.getOrElse { error("not written: $it") }
                        assertIs<End>(read { fail("the server answered") }.fold({ it }, { it }))
                    }.orReturn { fail("no connection: $it") }
                    // The server goes on serving.
                    val echoed =
                        connectTcp(Dial(LOOPBACK, port)) {
                            write { writeText("still here") }.getOrElse { error("not written: $it") }
                            readString(deadline = 5.seconds)
                        }
                    assertEquals("still here", echoed.orReturn { fail("no connection: $it") })
                    serving.cancelAndJoin()
                }.orReturn { fail("not bound: $it") }
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
    }
}
