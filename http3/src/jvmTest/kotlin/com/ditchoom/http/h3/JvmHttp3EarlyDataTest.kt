@file:OptIn(
    ExperimentalDatagramApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    InternalDatagramLoopApi::class,
    com.ditchoom.io.InternalIoApi::class,
)

package com.ditchoom.http.h3

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.deterministic
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.H3
import com.ditchoom.http.h3.client.forHttp3Client
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.server.NoneEarly
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.http.server.EarlyAnswer
import com.ditchoom.http.server.EarlyRequests
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.EarlyData
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.bindQuic
import com.ditchoom.quic.quiche.connectQuic
import com.ditchoom.quic.readEach
import com.ditchoom.quic.session.QuicEarlyDataOutcome
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.lendTo
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * HTTP/3 requests that arrive as 0-RTT (RFC 8470, RFC 9114 §10.9): a replay-safe request is answered
 * before the handshake completes, any other is held until it is confirmed and then answered normally.
 *
 * Every request here is written in the client's first flight while [HandshakeDropChannel] drops the
 * client's Handshake packets, so the server has the request but cannot complete its handshake until the
 * test lets the Finished through. Whether a request ran early is read from the server's handler: it
 * records whether the Finished was still being dropped when it ran.
 */
class JvmHttp3EarlyDataTest {
    private data class Handled(
        val method: String,
        val path: String,
        val beforeConfirmation: Boolean,
    )

    @Test
    fun anEarlyGetIsAnsweredBeforeTheHandshakeCompletes() =
        earlyDataTest(EarlyRequests.SafeMethods) { port, ticket, channel, handled ->
            val status =
                earlyRequests(port, ticket, listOf(Request("GET", "/index"))) { streams ->
                    val status = readStatus(streams.single())
                    // Every Handshake datagram since dropHandshakes() was dropped, so the server's handshake is
                    // incomplete. The client's Finished can still be in flight to the hold when the response
                    // arrives, so the drop that proves the hold caught it is awaited, not asserted.
                    assertTrue(channel.dropping, "the response arrived while the Finished was dropped")
                    withTimeout(STEP) { channel.awaitFirstDrop() }
                    channel.release()
                    status
                }
            assertEquals(200, status)
            assertEquals(Handled("GET", "/index", beforeConfirmation = true), withTimeout(STEP) { handled.receive() })
        }

    @Test
    fun anEarlyPostIsHeldUntilTheHandshakeIsConfirmedThenAnswered() =
        earlyDataTest(EarlyRequests.SafeMethods) { port, ticket, channel, handled ->
            val statuses =
                earlyRequests(port, ticket, listOf(Request("POST", "/submit"), Request("GET", "/index"))) { streams ->
                    // The GET, written after the POST, is answered early: the server is serving early requests.
                    assertEquals(200, readStatus(streams[1]))
                    assertEquals(Handled("GET", "/index", beforeConfirmation = true), withTimeout(STEP) { handled.receive() })
                    assertTrue(handled.isEmpty, "the POST ran before the handshake was confirmed: ${handled.tryReceive()}")
                    channel.release()
                    readStatus(streams[0])
                }
            assertEquals(200, statuses, "the held POST is answered normally once the handshake is confirmed — never 425")
            assertEquals(Handled("POST", "/submit", beforeConfirmation = false), withTimeout(STEP) { handled.receive() })
        }

    @Test
    fun aRuleOfTheAppsOwnOverridesTheMethodInBothDirections() =
        earlyDataTest(
            EarlyRequests.of { head ->
                when {
                    head.target.text == "/logout" -> EarlyAnswer.Wait
                    head.fields.text("idempotency-key") != null -> EarlyAnswer.RunNow
                    else -> EarlyRequests.SafeMethods.answer(head)
                }
            },
        ) { port, ticket, channel, handled ->
            val logout =
                earlyRequests(
                    port,
                    ticket,
                    listOf(Request("GET", "/logout"), Request("POST", "/pay", listOf(QpackHeaderField("idempotency-key", "k1")))),
                ) { streams ->
                    assertEquals(200, readStatus(streams[1]))
                    assertEquals(Handled("POST", "/pay", beforeConfirmation = true), withTimeout(STEP) { handled.receive() })
                    assertTrue(handled.isEmpty, "the GET marked unsafe ran before confirmation: ${handled.tryReceive()}")
                    channel.release()
                    readStatus(streams[0])
                }
            assertEquals(200, logout)
            assertEquals(Handled("GET", "/logout", beforeConfirmation = false), withTimeout(STEP) { handled.receive() })
        }

    @Test
    fun aServerNotGivenEarlyRequestsHoldsEveryEarlyRequestUntilTheHandshakeIsConfirmed() =
        earlyDataTest(NoneEarly) { port, ticket, channel, handled ->
            val statuses =
                earlyRequests(port, ticket, listOf(Request("GET", "/index"), Request("POST", "/submit"))) { streams ->
                    withTimeout(STEP) { channel.awaitFirstDrop() }
                    channel.release()
                    streams.map { readStatus(it) }
                }
            assertEquals(listOf(200, 200), statuses, "both are answered normally once the handshake is confirmed")
            val ran = listOf(withTimeout(STEP) { handled.receive() }, withTimeout(STEP) { handled.receive() })
            assertEquals(
                setOf(Handled("GET", "/index", beforeConfirmation = false), Handled("POST", "/submit", beforeConfirmation = false)),
                ran.toSet(),
                "not even the safe GET ran before the confirmation",
            )
        }

    // ---- harness --------------------------------------------------------------------------------

    private data class Request(
        val method: String,
        val path: String,
        val headers: List<QpackHeaderField> = emptyList(),
    )

    private fun earlyDataTest(
        early: EarlyRequests,
        body: suspend (Int, QuicSessionTicket, HandshakeDropChannel, Channel<Handled>) -> Unit,
    ) = recordedBlocking {
        withTimeout(60.seconds) {
            val socket =
                try {
                    UdpSocket.bind(
                        BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                        receiveBufferSize = 1500.bytes,
                        bufferFactory = leakedMemory(),
                    )
                } catch (e: UnsatisfiedLinkError) {
                    assumeTrue("Native lib not available: ${e.message}", false)
                    error("unreachable")
                }
            val channel = HandshakeDropChannel(socket)
            val handled = Channel<Handled>(Channel.UNLIMITED)
            val serverOptions = clientOptions.forServer().forHttp3Server()
            try {
                connectionScope {
                    val listener =
                        bindQuic(
                            Quiche,
                            channel,
                            H3,
                            tlsConfig(),
                            EarlyData.Accepted,
                            serverOptions,
                        ).getOrElse { fail("not serving: $it") }
                    val serving =
                        launch {
                            listener.serve {
                                val connection = this
                                connection.serveHttp3(early) {
                                    handled.send(
                                        Handled(request.head.method.token, request.head.target.text, beforeConfirmation = channel.dropping),
                                    )
                                    respond(h3Head(Status(200)))
                                }
                            }
                        }
                    try {
                        val port = listener.port
                        val ticket = firstConnection(port.number)
                        withTimeout(STEP) { handled.receive() }
                        channel.dropHandshakes()
                        body(port.number, ticket, channel, handled)
                    } finally {
                        serving.cancel()
                    }
                }
            } finally {
                socket.close()
            }
        }
    }

    private val clientOptions =
        QuicClientOptions.Default
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withMigration(ClientMigration.Never)

    /** A first request on a full handshake; returns the session ticket the server issued on it. */
    private suspend fun firstConnection(port: Int): QuicSessionTicket {
        val kept = KeptTicket()
        val options = clientOptions.forHttp3Client().withSessionStore(QuicSessionStore.Supplied(kept))
        val status =
            connectQuic(Quiche, Dial("127.0.0.1", port), H3, options, TransportConfig.Default.leaked().withConnectTimeout(STEP)) {
                val connection = this
                connection
                    .openStream {
                        send.seam.write(requestBytes(Request("GET", "/first")), SendEnd.Finish)
                        readStatus(receive)
                    }.getOrElse { fail("no stream: $it") }
            }.getOrElse { fail("not connected: $it") }
        assertEquals(200, status)
        return withTimeout(STEP) { kept.ticket.await() }
    }

    /**
     * Resume with [ticket], writing each of [requests] on its own stream as 0-RTT. The one candidate is
     * `127.0.0.1`, so the write block runs once and the streams it publishes belong to the connection that won.
     */
    private suspend fun <R> earlyRequests(
        port: Int,
        ticket: QuicSessionTicket,
        requests: List<Request>,
        onStreams: suspend (List<QuicReceiveStream>) -> R,
    ): R {
        val early = CompletableDeferred<List<QuicReceiveStream>>()
        val options =
            clientOptions.forHttp3Client().withSessionStore(QuicSessionStore.NotKept).withResumption(
                QuicResumption.ResumeWithEarlyData(ticket) {
                    early.complete(
                        requests.map { request ->
                            val (send, receive) = open().getOrElse { throw AssertionError("no stream for $request: $it") }
                            assertEquals<StreamWrite>(
                                StreamWrite.Written,
                                send.seam.write(requestBytes(request), SendEnd.Finish),
                                "$request",
                            )
                            receive
                        },
                    )
                },
            )
        return connectQuic(Quiche, Dial("127.0.0.1", port), H3, options, TransportConfig.Default.leaked().withConnectTimeout(STEP)) {
            val connection = this
            assertEquals(
                QuicResumptionOutcome.Resumed(QuicEarlyDataOutcome.Accepted),
                connection.handshake.resumption,
                "0-RTT must be accepted",
            )
            onStreams(withTimeout(STEP) { early.await() })
        }.getOrElse { fail("not connected: $it") }
    }

    /** The one ticket a server issues, kept as the app's own cache keeps it. */
    private class KeptTicket : QuicSessionCache {
        val ticket = CompletableDeferred<QuicSessionTicket>()

        override suspend fun take(server: QuicSessionKey): QuicSessionTicketState = QuicSessionTicketState.NotIssued

        override suspend fun keep(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) {
            this.ticket.complete(ticket)
        }

        override suspend fun restore(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) = Unit
    }

    /** A request HEADERS frame, static QPACK only. */
    private fun requestBytes(request: Request): ReadBuffer {
        val fields =
            listOf(
                QpackHeaderField(":method", request.method),
                QpackHeaderField(":scheme", "https"),
                QpackHeaderField(":authority", "localhost"),
                QpackHeaderField(":path", request.path),
            ) + request.headers
        val size = QpackFieldSectionCodec.wireSize(fields, EncodeContext.Empty).min
        check(size < 64.bytes) { "a one-byte frame length is all this writes" }
        val out = BufferFactory.deterministic().allocate(size + 2.bytes)
        out.writeByte(0x01) // HEADERS
        out.writeByte(size.toIntOrThrow().toByte())
        QpackFieldSectionCodec.encode(out, fields, EncodeContext.Empty)
        out.resetForRead()
        return out
    }

    /** Read [stream] to its end and return the `:status` of the response HEADERS frame it starts with. */
    private suspend fun readStatus(stream: QuicReceiveStream): Int {
        val bytes = mutableListOf<Byte>()
        stream.seam.readEach { chunk -> while (chunk.remaining() > 0) bytes += chunk.readByte() }
        return statusOf(bytes)
    }

    private fun statusOf(bytes: List<Byte>): Int {
        var at = 0

        fun varInt(): Long {
            val first = bytes[at].toInt() and 0xff
            val width = 1 shl (first shr 6)
            var value = (first and 0x3f).toLong()
            for (i in 1 until width) value = (value shl 8) or (bytes[at + i].toLong() and 0xff)
            at += width
            return value
        }
        assertEquals(0x01L, varInt(), "the response starts with HEADERS")
        val length = varInt().toInt()
        val section = BufferFactory.deterministic().allocate(length.bytes)
        for (i in 0 until length) section.writeByte(bytes[at + i])
        section.resetForRead()
        val status = QpackFieldSectionCodec.decode(section, DecodeContext.Empty).first { it.name == ":status" }
        return status.value.toInt()
    }

    private fun tlsConfig(): QuicTlsConfig {
        fun path(name: String) =
            java.io
                .File(
                    (this::class.java.classLoader.getResource("certs/$name") ?: error("Test cert not found: certs/$name")).toURI(),
                ).absolutePath
        return QuicTlsConfig.of(pemIdentity(pathOf(path("cert.crt")), pathOf(path("cert.key"))))
    }

    private companion object {
        val STEP = 20.seconds
    }
}

/**
 * While [dropping], drops every inbound datagram carrying a QUIC v1 Handshake packet, coalesced or not, so
 * the server never receives the client's Finished. [release] lets the client's retransmission through.
 */
private class HandshakeDropChannel(
    private val delegate: AnyPeerDatagramChannel,
) : AnyPeerDatagramChannel by delegate {
    @Volatile
    private var drop: Drop = Drop.Passing

    val dropping: Boolean get() = drop is Drop.Dropping

    private val firstDrop = CompletableDeferred<Unit>()

    suspend fun awaitFirstDrop(): Unit = firstDrop.await()

    fun dropHandshakes() {
        drop = Drop.Dropping
    }

    fun release() {
        drop = Drop.Passing
    }

    private val lender = DatagramLender()

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        while (true) {
            val result = delegate.receiveCopied()
            if (result is CopiedReceive.Received && drop is Drop.Dropping && carriesHandshake(result.datagram.payload)) {
                result.datagram.payload.freeNativeMemory()
                firstDrop.complete(Unit)
                continue
            }
            return result.lendTo(lender, handler)
        }
    }

    private sealed interface Drop {
        data object Passing : Drop

        data object Dropping : Drop
    }

    private fun carriesHandshake(payload: PlatformBuffer): Boolean {
        var at = payload.position()
        val end = payload.limit()

        fun varIntAt(index: Int): Pair<Long, Int> {
            val first = payload[index].toInt() and 0xff
            val width = 1 shl (first shr 6)
            var value = (first and 0x3f).toLong()
            for (i in 1 until width) value = (value shl 8) or (payload[index + i].toLong() and 0xff)
            return value to width
        }
        while (at < end) {
            val first = payload[at].toInt() and 0xff
            if (first and 0x80 == 0) return false
            val type = (first shr 4) and 0x03
            if (type == 2) return true
            if (type == 3) return false
            var cursor = at + 5
            cursor += 1 + (payload[cursor].toInt() and 0xff)
            cursor += 1 + (payload[cursor].toInt() and 0xff)
            if (type == 0) {
                val (token, width) = varIntAt(cursor)
                cursor += width + token.toInt()
            }
            val (length, width) = varIntAt(cursor)
            at = cursor + width + length.toInt()
        }
        return false
    }
}
