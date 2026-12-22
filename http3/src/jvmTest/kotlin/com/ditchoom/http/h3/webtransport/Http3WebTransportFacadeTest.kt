@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.address.BindTo
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.io.Arrival
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.openSendStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.WebTransportFailure
import com.ditchoom.webtransport.WebTransportRejected
import com.ditchoom.webtransport.WebTransportSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** The neutral facade over a real http3 server: [connectWebTransport] in its forms, the owner, and failures. */
class Http3WebTransportFacadeTest {
    private fun certPath(name: String): String {
        val url = this::class.java.classLoader.getResource("certs/$name") ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    private val tls = QuicTlsConfig.of(certPath("cert.crt"), certPath("cert.key"))
    private val client = QuicOptions.Default.withPeerVerification(PeerVerification.Skipped)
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
            options = Http3ServerOptions.Default.withWebTransport(WebTransportUse.On()),
            config = TransportConfig.Default.leaked(),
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
                    offer.reject(Status.Forbidden)
                }
            },
            onRequest = { respond(h3Head(Status.NotFound)) },
        ) { block(port.number) }.getOrElse { fail("server not serving: $it") }

    @Test
    fun connectAndTheBidiStreamEchoes() =
        recordedBlocking {
            echoServer { port ->
                val session = sessions.connect("https://localhost:$port/wt", client)
                try {
                    val stream = session.openBidiStream()
                    val out = text("hello")
                    stream.write(out)
                    out.freeIfNeeded()
                    val reply = withTimeout(10.seconds) { stream.read { readString() } }
                    assertEquals("echo:hello", reply.value())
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
                val session = sessions.connect("https://localhost:$port/", client)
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
                    connectWebTransport(Quiche, Url.Https("https://localhost:$port/wt"), quicOptions = client) {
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
        stream.write(out)
        out.freeIfNeeded()
        return withTimeout(10.seconds) { stream.read { readString() } }.value()
    }

    @Test
    fun aServerThatRejectsTheConnectIsATypedConnectRejected() =
        recordedBlocking {
            echoServer(accepting = false) { port ->
                val failed = sessions.owner.connectWebTransport(Quiche, Url.Https("https://localhost:$port/wt"), quicOptions = client)
                val why = failed.fold({ fail("a rejected CONNECT made a session") }, { it })
                assertEquals(WebTransportFailure.ConnectRejected(403), assertIs<WebTransportRejected>(why).failure)
            }
        }

    @Test
    fun anUnreachableServerIsASessionFailureNotAHang() =
        recordedBlocking {
            val failed =
                withTimeout(
                    30.seconds,
                ) { sessions.owner.connectWebTransport(Quiche, Url.Https("https://localhost:1/wt"), quicOptions = client) }
            failed.fold({ fail("an unreachable server made a session") }, { it })
            Unit
        }

    @Test
    fun aDatagramSentOnTheSessionIsAcceptedOrTyped() =
        recordedBlocking {
            echoServer { port ->
                val session = sessions.connect("https://localhost:$port/wt", client)
                try {
                    val ping = text("ping")
                    session.datagrams.send(ping)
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
                val session = sessions.connect("https://localhost:$port/wt", client)
                try {
                    val got = CompletableDeferred<Pair<String, End>>()
                    val accepting =
                        launch {
                            session.acceptUniEach { arrival ->
                                val incoming = (arrival as Arrival.Confirmed).stream
                                val text = incoming.read { readString() }.value()
                                got.complete(text to incoming.read { }.fold({ error("more bytes") }, { it as End }))
                            }
                        }
                    val (text, end) = withTimeout(10.seconds) { got.await() }
                    assertEquals("from-server", text)
                    assertEquals(End.PeerFinished, end)
                    accepting.cancel()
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
                    val session = sessions.connect("https://localhost:$port/wt", client)
                    try {
                        assertEquals(
                            "dgram",
                            withTimeout(
                                10.seconds,
                            ) {
                                (
                                    session.datagrams.receive {
                                        it.payload.readString()
                                    } as DatagramReceipt.Received
                                ).value
                            },
                        )
                    } finally {
                        session.close()
                    }
                }
            }
        }
}

private fun <T> Outcome<T>.value(): T = fold({ it }, { error("failed: $it") })
