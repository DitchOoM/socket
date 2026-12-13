package com.ditchoom.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readString
import com.ditchoom.buffer.writeString
import com.ditchoom.http.h3.server.withHttp3Server
import com.ditchoom.http.h3.webtransport.WebTransportStream
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.read
import com.ditchoom.io.testkit.buffer
import com.ditchoom.io.testkit.isPeerFinished
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.openSendStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.quic.handleStreams

/** The neutral facade over a real http3 server: [connect], [connectMultiplexed] with [MultiplexedWebTransport.openSession], and failures. */
class Http3WebTransportFacadeTest {
    private fun certPath(name: String): String {
        val url = this::class.java.classLoader.getResource("certs/$name") ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    private val tls = QuicTlsConfig(certChainPath = certPath("cert.crt"), privKeyPath = certPath("cert.key"))
    private val client = Http3WebTransportConfig(quicOptions = QuicOptions.Default.withPeerVerification(PeerVerification.Skipped))

    private fun text(value: String): ReadBuffer =
        BufferFactory.managed().allocate(value.length.bytes).also {
            it.writeString(value)
            it.resetForRead()
        }

    private fun ReadBuffer.string(): String = readString(remaining())

    /** A server whose sessions echo the first bidirectional stream as `echo:` + its text and echo datagrams as `pong:`. */
    private suspend fun <R> echoServer(
        accepting: Boolean = true,
        onSession: suspend (com.ditchoom.http.h3.webtransport.WebTransportSession) -> Unit = {},
        block: suspend (port: Int) -> R,
    ): R =
        withHttp3Server(
            Quiche,
            tlsConfig = tls,
            quicOptions = QuicOptions.Default.withPeerVerification(PeerVerification.Skipped),
            webTransport = WebTransportUse.On(),
            onWebTransport = { offer ->
                if (accepting) {
                    offer.accept { session ->
                        onSession(session)
                        session.handleStreams { incoming ->
                            val stream = incoming as WebTransportStream
                            val read = stream.receive.read { it.string() }.fold({ it }, { "" })
                            val reply = text("echo:$read")
                            try {
                                stream.send.write(reply, com.ditchoom.quic.SendEnd.Finish)
                            } finally {
                                reply.freeIfNeeded()
                            }
                        }
                    }
                } else {
                    offer.reject(403)
                }
            },
            onRequest = { },
        ) { block(port) }.getOrElse { fail("server not serving: $it") }

    @Test
    fun connectAndTheBidiStreamEchoes() =
        recordedBlocking {
            echoServer { port ->
                val session = webTransportSupport().connect("https://localhost:$port/wt", client)
                try {
                    val stream = session.openBidiStream()
                    val out = text("hello")
                    stream.writeFully(out, stream.writePolicy.toDuration())
                    out.freeIfNeeded()
                    val reply = withTimeout(10.seconds) { stream.read() }
                    assertEquals("echo:hello", reply.buffer().string())
                } finally {
                    session.close()
                }
                assertTrue(session.isClosed)
            }
        }

    @Test
    fun openSessionOnAMultiplexedConnectionOpensSessionsOnePerCall() =
        recordedBlocking {
            echoServer { port ->
                val multiplexed =
                    (webTransportSupport() as WebTransportSupport.Multiplexed).connectMultiplexed(
                        "https://localhost:$port/",
                        client,
                    )
                try {
                    val first = multiplexed.openSession("/one")
                    assertEquals("echo:one", first.echo("one"))
                    first.close(7u, "done")
                    assertEquals(WebTransportCloseInfo(7u, "done"), withTimeout(10.seconds) { first.awaitClosed() })
                    val second = multiplexed.openSession("/two")
                    assertEquals("echo:two", second.echo("two"), "the connection serves the next session after the first closed")
                    assertTrue(!second.isClosed)
                    second.close()
                } finally {
                    multiplexed.close()
                }
            }
        }

    private suspend fun WebTransportSession.echo(word: String): String {
        val stream = openBidiStream()
        val out = text(word)
        stream.writeFully(out, stream.writePolicy.toDuration())
        out.freeIfNeeded()
        return withTimeout(10.seconds) { stream.read() }.buffer().string()
    }

    @Test
    fun aServerThatRejectsTheConnectIsATypedConnectRejected() =
        recordedBlocking {
            echoServer(accepting = false) { port ->
                val raised = assertFailsWith<WebTransportException> { webTransportSupport().connect("https://localhost:$port/wt", client) }
                assertEquals(WebTransportFailure.ConnectRejected(403), raised.failure)
            }
        }

    @Test
    fun anUnreachableServerIsASessionFailureNotAHang() =
        recordedBlocking {
            val raised =
                assertFailsWith<WebTransportException> {
                    withTimeout(30.seconds) { webTransportSupport().connect("https://localhost:1/wt", client) }
                }
            assertIs<WebTransportFailure.SessionError>(raised.failure)
            Unit
        }

    @Test
    fun aNonHttpsUrlIsRefusedBeforeAnythingIsDialed() =
        recordedBlocking {
            assertFailsWith<IllegalArgumentException> { webTransportSupport().connect("http://localhost:4433/wt", client) }
            Unit
        }

    @Test
    fun aDatagramSentOnTheSessionIsAcceptedOrTyped() =
        recordedBlocking {
            echoServer { port ->
                val session = webTransportSupport().connect("https://localhost:$port/wt", client)
                try {
                    val ping = text("ping")
                    session.sendDatagram(ping)
                    ping.freeIfNeeded()
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun aStreamTheServerOpensArrivesOnIncomingUniStreamsAndEndsAtItsFin() =
        recordedBlocking {
            val server: suspend (com.ditchoom.http.h3.webtransport.WebTransportSession) -> Unit = { session ->
                session.openSendStream { it.write(text("from-server"), com.ditchoom.quic.SendEnd.Finish) }
            }
            echoServer(onSession = { launchedBy -> server(launchedBy) }) { port ->
                val session = webTransportSupport().connect("https://localhost:$port/wt", client)
                try {
                    val incoming = withTimeout(10.seconds) { session.incomingUniStreams.first() }
                    assertEquals("from-server", withTimeout(10.seconds) { incoming.read() }.buffer().string())
                    assertTrue(withTimeout(10.seconds) { incoming.read() }.isPeerFinished())
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun aDatagramTheServerSendsArrivesOnTheDatagramsFlowWithItsBytes() =
        recordedBlocking {
            echoServer(
                onSession = { session ->
                    // Datagrams are unreliable: the server repeats until the client has read one.
                    kotlinx.coroutines.coroutineScope {
                        val sender =
                            launch {
                                while (true) {
                                    val out = text("dgram")
                                    session.datagrams.send(out)
                                    out.freeIfNeeded()
                                    kotlinx.coroutines.delay(50)
                                }
                            }
                        launch {
                            session.awaitEnd()
                            sender.cancel()
                        }
                    }
                },
            ) { port ->
                val session = webTransportSupport().connect("https://localhost:$port/wt", client)
                try {
                    assertEquals("dgram", withTimeout(10.seconds) { session.datagrams.first() }.string())
                } finally {
                    session.close()
                }
            }
        }
}
