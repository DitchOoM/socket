@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.testkit.contract.TlsHalfClose
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readCopyOrNull
import com.ditchoom.transport.readString
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.TlsVersion
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A TLS server on a TCP listener, against this library's own TLS client, on every platform that can terminate TLS; the rest
 * record a typed skip ([withTlsServer]).
 */
class ServerTlsTests {
    private fun client(offer: List<ApplicationProtocol> = emptyList()) =
        TcpConfig.client(
            TransportConfig.Default
                .leaked()
                .withConnectTimeout(10.seconds),
            tls = TlsConfig.Insecure.withApplicationProtocols(offer),
        )

    @Test
    fun anAcceptedConnectionCarriesBytesOverTls13AndReportsWhatItNegotiated() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val seen = CompletableDeferredNegotiation()
            withTlsServer(ServerTlsTests::class, handler = {
                seen.complete(negotiated)
                echoUntilEnd()
            }) { port ->
                connectTcp(Dial(LOOPBACK, port), client()) {
                    write { writeText("ping") }.orThrow()
                    assertEquals("ping", readString(deadline = 5.seconds))
                    assertEquals(TlsVersion.Tls13, negotiated.version)
                }.orReturn { error("no connection: $it") }
                val server = withTimeout(10.seconds) { seen.await() }
                assertEquals(TlsVersion.Tls13, server.version)
                assertEquals(ProtocolNegotiation.NotOffered, server.alpn)
            }
        }

    @Test
    fun theServerPicksItsMostPreferredProtocolTheClientOffered() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val seen = CompletableDeferredNegotiation()
            val tls = testServerTls().withApplicationProtocols(listOf(ApplicationProtocol("h2"), ApplicationProtocol("http/1.1")))
            withTlsServer(ServerTlsTests::class, tls, handler = {
                seen.complete(negotiated)
                echoUntilEnd()
            }) { port ->
                connectTcp(Dial(LOOPBACK, port), client(listOf(ApplicationProtocol("http/1.1"), ApplicationProtocol("h2")))) {
                    assertEquals(ProtocolNegotiation.Agreed(ApplicationProtocol("h2")), negotiated.alpn)
                    write { writeText("x") }.orThrow()
                    assertEquals("x", readString(deadline = 5.seconds))
                }.orReturn { error("no connection: $it") }
                assertEquals(ProtocolNegotiation.Agreed(ApplicationProtocol("h2")), withTimeout(10.seconds) { seen.await() }.alpn)
            }
        }

    @Test
    fun aClientThatEndsItsDirectionIsReadToItsEndAndStillReadsTheAnswer() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            if (skippedOnArt(ServerTlsTests::class, ART_NO_HALF_CLOSE)) return@runTestNoTimeSkipping
            if (tlsHalfClose == TlsHalfClose.NotOnTheWire) {
                // The client under test cannot end its direction under TLS here (Network.framework has no TLS half-close).
                recordSkip(
                    ServerTlsTests::class,
                    SkipReason.TransportUnavailable("this platform's TLS client cannot end its own direction"),
                    gate = SkipGate.HostCannotProvideIt("TLS half-close"),
                )
                return@runTestNoTimeSkipping
            }
            withTlsServer(ServerTlsTests::class, handler = {
                val got = StringBuilder()
                while (true) {
                    val b =
                        readCopyOrNull(
                            com.ditchoom.io.Deadline
                                .Within(10.seconds),
                        ) ?: break
                    while (b.hasRemaining()) got.append(b.readByte().toInt().toChar())
                    b.freeIfNeeded()
                }
                // The client's close_notify was read; the server's answer still reaches it.
                write { writeText("pong:$got") }.orThrow()
                closeWriteIfPossible()
            }) { port ->
                connectTcp(Dial(LOOPBACK, port), client()) {
                    write { writeText("ping") }.orThrow()
                    closeWriteOrFail()
                    assertEquals("pong:ping", readToEndString())
                }.orReturn { error("no connection: $it") }
            }
        }

    @Test
    fun twoMebibytesEachWayArriveIntact() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            if (skippedOnArt(ServerTlsTests::class, ART_NO_HALF_CLOSE)) return@runTestNoTimeSkipping
            val size = 2 * 1024 * 1024
            withTlsServer(ServerTlsTests::class) { port ->
                connectTcp(Dial(LOOPBACK, port), client()) {
                    val socket = this
                    val writing =
                        async {
                            var sent = 0
                            while (sent < size) {
                                val n = minOf(16 * 1024, size - sent)
                                val b = BufferFactory.managed().allocate(n.bytes)
                                for (i in 0 until n) b.writeByte(((sent + i) % 251).toByte())
                                b.resetForRead()
                                socket.writeAll(b)
                                sent += n
                            }
                            socket.closeWriteIfPossible()
                        }
                    var received = 0
                    while (true) {
                        val b =
                            socket.readCopyOrNull(
                                com.ditchoom.io.Deadline
                                    .Within(20.seconds),
                            ) ?: break
                        while (b.hasRemaining()) {
                            assertEquals(((received) % 251).toByte(), b.readByte(), "byte $received")
                            received++
                        }
                        b.freeIfNeeded()
                    }
                    writing.await()
                    assertEquals(size, received)
                }.orReturn { error("no connection: $it") }
            }
        }

    @Test
    fun manyHandshakesAtOnceAllComplete() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            withTlsServer(ServerTlsTests::class) { port ->
                val answers =
                    (0 until 32)
                        .map { n ->
                            async {
                                connectTcp(Dial(LOOPBACK, port), client()) {
                                    write { writeText("hello $n") }.orThrow()
                                    readString(deadline = 10.seconds)
                                }.orReturn { error("no connection $n: $it") }
                            }
                        }.awaitAll()
                assertEquals((0 until 32).map { "hello $it" }, answers)
            }
        }

    @Test
    fun aPlaintextClientIsRefusedAndTheListenerKeepsAccepting() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val events = ServerEvents()
            withTlsServer(
                ServerTlsTests::class,
                config = TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer),
            ) { port ->
                // Bytes that are not a ClientHello.
                val plain = TcpConnection.connect(Dial(LOOPBACK, port), ClientTls.Plaintext).orReturn { error("no connection: $it") }
                plain.write { writeText("GET / HTTP/1.0\r\n\r\n") }.orThrow()
                val refused = events.next<HandshakeRefused>()
                assertIs<TransportFailure.Tls>(assertIs<TransportException>(refused.failure).failure)
                plain.closeInBackground()
                // The next client is served.
                connectTcp(Dial(LOOPBACK, port), client()) {
                    write { writeText("still here") }.orThrow()
                    assertEquals("still here", readString(deadline = 5.seconds))
                }.orReturn { error("no connection: $it") }
            }
        }

    @Test
    fun aClientThatConnectsAndSaysNothingHoldsUpNoOneElse() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            withTlsServer(ServerTlsTests::class) { port ->
                val silent = TcpConnection.connect(Dial(LOOPBACK, port), ClientTls.Plaintext).orReturn { error("no connection: $it") }
                connectTcp(Dial(LOOPBACK, port), client()) {
                    write { writeText("served") }.orThrow()
                    assertEquals("served", readString(deadline = 5.seconds))
                }.orReturn { error("no connection: $it") }
                silent.closeInBackground()
                assertTrue(true)
            }
        }

    @Test
    fun aHandshakeThatDoesNotFinishInTheConnectTimeoutIsRefused() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val events = ServerEvents()
            withTlsServer(
                ServerTlsTests::class,
                config =
                    TransportConfig.Default
                        .leaked()
                        .withConnectTimeout(1.seconds)
                        .observe(AllLayers.Info, events.observer),
            ) { port ->
                val silent = TcpConnection.connect(Dial(LOOPBACK, port), ClientTls.Plaintext).orReturn { error("no connection: $it") }
                assertIs<TransportFailure.Tls>(assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure)
                silent.closeInBackground()
            }
        }

    private suspend fun TcpConnection.readToEndString(): String {
        val text = StringBuilder()
        while (true) {
            val b =
                readCopyOrNull(
                    com.ditchoom.io.Deadline
                        .Within(10.seconds),
                ) ?: return text.toString()
            while (b.hasRemaining()) text.append(b.readByte().toInt().toChar())
            b.freeIfNeeded()
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
    }
}

/** A one-shot hand-off of the server side's negotiation to the test body. */
private class CompletableDeferredNegotiation {
    private val d = kotlinx.coroutines.CompletableDeferred<com.ditchoom.transport.tls.Tls.Negotiated>()

    fun complete(n: com.ditchoom.transport.tls.Tls.Negotiated) = d.complete(n)

    suspend fun await() = d.await()
}
