package com.ditchoom.webtransport

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.h3.server.bindHttp3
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
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.openSendStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort
import com.ditchoom.http.Url

/** The neutral facade over a real http3 server: [connectWebTransport] in its forms, the owner, and failures. */
class Http3WebTransportFacadeTest {
    private fun certPath(name: String): String {
        val url = this::class.java.classLoader.getResource("certs/$name") ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    private val tls = QuicTlsConfig(certChainPath = certPath("cert.crt"), privKeyPath = certPath("cert.key"))
    private val client = Http3WebTransportConfig(quicOptions = QuicOptions.Default.withPeerVerification(PeerVerification.Skipped))
    private val sessions = SessionOwner()

    @AfterTest
    fun endSessions() = recordedBlocking { sessions.end() }

    private fun text(value: String): ReadBuffer =
        BufferFactory.managed().allocate(value.length.bytes).also {
            it.writeText(value)
            it.resetForRead()
        }

    private fun ReadBuffer.string(): String = readText(remaining())

    /** A server whose sessions echo the first bidirectional stream as `echo:` + its text and echo datagrams as `pong:`. */
    private suspend fun <R> echoServer(
        accepting: Boolean = true,
        onSession: suspend (com.ditchoom.http.h3.webtransport.WebTransportSession) -> Unit = {},
        block: suspend (port: Int) -> R,
    ): R =
        bindHttp3(
            Quiche,
            tls = tls,
            at = BindTo.Ephemeral,
            quicOptions = QuicOptions.Default.withPeerVerification(PeerVerification.Skipped),
            webTransport = WebTransportUse.On(),
            onWebTransport = { offer ->
                if (accepting) {
                    offer.accept {
                        onSession(this)
                        handleStreams {
                            val stream = this as WebTransportStream
                            val read = stream.receive.read { readString() }.fold({ it }, { "" })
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
                val session = sessions.connect(Dial("https://localhost:$port/wt", client))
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
    fun theSessionBelongsToItsOwnerWhichAsksTheServerToDrainAndWaitsForTheServerToEndIt() =
        recordedBlocking {
            // The server ends its session when the owner's graceful end asks it to wind down (WT_DRAIN_SESSION): the end waits for that.
            echoServer(
                onSession = { server ->
                    server.awaitDrain()
                    server.close()
                },
            ) { port ->
                val session = sessions.connect(Dial("https://localhost:$port/", client))
                assertTrue(!session.isClosed)
                val report =
                    sessions.owner.shutdown(
                        com.ditchoom.transport.Shutdown
                            .Graceful(30.seconds),
                    )
                assertTrue(session.isClosed, "the owner's end ended the session")
                assertEquals(com.ditchoom.transport.ShutdownReport.Clean, report, "the session finished in flight: nothing was left")
            }
        }

    @Test
    fun theBlockFormClosesTheSessionAndItsConnectionWhenItEnds() =
        recordedBlocking {
            echoServer { port ->
                var seen: WebTransportSession? = null
                val outcome =
                    connectWebTransport(Url.Https("https://localhost:$port/wt"), client) {
                        seen = this
                        echo("block")
                    }
                assertEquals("echo:block", outcome.getOrElse { fail("no session: $it") })
                assertTrue(seen!!.isClosed, "the session is closed when the block ends")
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
                val failed = sessions.owner.connectWebTransport(Url.Https("https://localhost:$port/wt"), client)
                val why = failed.fold({ fail("a rejected CONNECT made a session") }, { it })
                assertEquals(WebTransportFailure.ConnectRejected(403), assertIs<WebTransportRejected>(why).failure)
            }
        }

    @Test
    fun anUnreachableServerIsASessionFailureNotAHang() =
        recordedBlocking {
            val failed = withTimeout(30.seconds) { sessions.owner.connectWebTransport(Url.Https("https://localhost:1/wt"), client) }
            failed.fold({ fail("an unreachable server made a session") }, { it })
            Unit
        }

    @Test
    fun aNonHttpsUrlIsRefusedBeforeAnythingIsDialed() =
        recordedBlocking {
            val why =
                sessions.owner
                    .connectWebTransport(
                        Url.Https("http://localhost:4433/wt"),
                        client,
                    ).fold({ fail("a non-https URL made a session") }, { it })
            assertEquals(
                WebTransportFailure.InvalidUrl("http://localhost:4433/wt", WebTransportUrlProblem.NotHttps),
                assertIs<WebTransportRejected>(why).failure,
            )
        }

    @Test
    fun aDatagramSentOnTheSessionIsAcceptedOrTyped() =
        recordedBlocking {
            echoServer { port ->
                val session = sessions.connect(Dial("https://localhost:$port/wt", client))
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
                session.openSendStream { write(text("from-server"), com.ditchoom.quic.SendEnd.Finish) }
            }
            echoServer(onSession = { launchedBy -> server(launchedBy) }) { port ->
                val session = sessions.connect(Dial("https://localhost:$port/wt", client))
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
            // The whole body is bounded, the server's end included: a stuck end fails here with the flight bundle, not at the run's outer kill.
            withTimeout(60.seconds) {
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
                    val session = sessions.connect(Dial("https://localhost:$port/wt", client))
                    try {
                        assertEquals("dgram", withTimeout(10.seconds) { session.datagrams.first() }.string())
                    } finally {
                        session.close()
                    }
                }
            }
        }
}
