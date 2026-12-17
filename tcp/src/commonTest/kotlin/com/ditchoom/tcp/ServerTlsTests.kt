@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ProtocolNegotiation
import com.ditchoom.transport.SSLSocketException
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TlsVersion
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readCopyOrNull
import com.ditchoom.transport.readString
import com.ditchoom.transport.writeString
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
        TransportConfig.Default
            .leaked()
            .withConnectTimeout(10.seconds)
            .withTls(TlsConfig.Insecure.withApplicationProtocols(offer))

    @Test
    fun anAcceptedConnectionCarriesBytesOverTls13AndReportsWhatItNegotiated() =
        runTestNoTimeSkipping {
            val seen = CompletableDeferredNegotiation()
            withTlsServer(ServerTlsTests::class, handler = {
                seen.complete(negotiated)
                echoUntilEnd()
            }) { port ->
                TcpConnection
                    .connect(LOOPBACK, port, client()) {
                        writeString("ping")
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
            val seen = CompletableDeferredNegotiation()
            val tls = testServerTls().withApplicationProtocols(listOf(ApplicationProtocol.Http2, ApplicationProtocol.Http1))
            withTlsServer(ServerTlsTests::class, tls, handler = {
                seen.complete(negotiated)
                echoUntilEnd()
            }) { port ->
                TcpConnection
                    .connect(LOOPBACK, port, client(listOf(ApplicationProtocol.Http1, ApplicationProtocol.Http2))) {
                        assertEquals(ProtocolNegotiation.Agreed(ApplicationProtocol.Http2), negotiated.alpn)
                        writeString("x")
                        assertEquals("x", readString(deadline = 5.seconds))
                    }.orReturn { error("no connection: $it") }
                assertEquals(ProtocolNegotiation.Agreed(ApplicationProtocol.Http2), withTimeout(10.seconds) { seen.await() }.alpn)
            }
        }

    @Test
    fun aClientThatEndsItsDirectionIsReadToItsEndAndStillReadsTheAnswer() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (skippedOnArt(ServerTlsTests::class, ART_NO_HALF_CLOSE)) return@runTestNoTimeSkipping
            if (tlsWriteShutdown == WriteShutdown.Unsupported) {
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
                writeString("pong:$got")
                shutdownWrite()
            }) { port ->
                TcpConnection
                    .connect(LOOPBACK, port, client()) {
                        writeString("ping")
                        assertEquals(WriteShutdown.Sent, shutdownWrite())
                        assertEquals("pong:ping", readToEndString())
                    }.orReturn { error("no connection: $it") }
            }
        }

    @Test
    fun twoMebibytesEachWayArriveIntact() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (skippedOnArt(ServerTlsTests::class, ART_NO_HALF_CLOSE)) return@runTestNoTimeSkipping
            val size = 2 * 1024 * 1024
            withTlsServer(ServerTlsTests::class) { port ->
                TcpConnection
                    .connect(LOOPBACK, port, client()) {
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
                                socket.shutdownWrite()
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
            withTlsServer(ServerTlsTests::class) { port ->
                val answers =
                    (0 until 32)
                        .map { n ->
                            async {
                                TcpConnection
                                    .connect(LOOPBACK, port, client()) {
                                        writeString("hello $n")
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
            val events = ServerEvents()
            withTlsServer(
                ServerTlsTests::class,
                config = TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer),
            ) { port ->
                // Bytes that are not a ClientHello.
                val plain = TcpConnection.connect(LOOPBACK, port).orReturn { error("no connection: $it") }
                plain.writeString("GET / HTTP/1.0\r\n\r\n")
                val refused = events.next<HandshakeRefused>()
                assertIs<SSLSocketException>(refused.failure)
                plain.close()
                // The next client is served.
                TcpConnection
                    .connect(LOOPBACK, port, client()) {
                        writeString("still here")
                        assertEquals("still here", readString(deadline = 5.seconds))
                    }.orReturn { error("no connection: $it") }
            }
        }

    @Test
    fun aClientThatConnectsAndSaysNothingHoldsUpNoOneElse() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            withTlsServer(ServerTlsTests::class) { port ->
                val silent = TcpConnection.connect(LOOPBACK, port).orReturn { error("no connection: $it") }
                TcpConnection
                    .connect(LOOPBACK, port, client()) {
                        writeString("served")
                        assertEquals("served", readString(deadline = 5.seconds))
                    }.orReturn { error("no connection: $it") }
                silent.close()
                assertTrue(true)
            }
        }

    @Test
    fun aHandshakeThatDoesNotFinishInTheConnectTimeoutIsRefused() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val events = ServerEvents()
            withTlsServer(
                ServerTlsTests::class,
                config =
                    TransportConfig.Default
                        .leaked()
                        .withConnectTimeout(1.seconds)
                        .observe(AllLayers.Info, events.observer),
            ) { port ->
                val silent = TcpConnection.connect(LOOPBACK, port).orReturn { error("no connection: $it") }
                assertIs<SSLSocketException>(events.next<HandshakeRefused>().failure)
                silent.close()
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
    private val d = kotlinx.coroutines.CompletableDeferred<com.ditchoom.transport.Tls.Negotiated>()

    fun complete(n: com.ditchoom.transport.Tls.Negotiated) = d.complete(n)

    suspend fun await() = d.await()
}
