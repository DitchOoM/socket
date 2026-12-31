@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.bytes
import com.ditchoom.io.read
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.ConnectionOver
import com.ditchoom.quic.DatagramReceived
import com.ditchoom.quic.DatagramSent
import com.ditchoom.quic.Doer
import com.ditchoom.quic.HandshakeMilestone
import com.ditchoom.quic.HandshakeStepTaken
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.Quic
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnected
import com.ditchoom.quic.QuicEnded
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicPhaseEnded
import com.ditchoom.quic.QuicPhaseStarted
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamDelivered
import com.ditchoom.quic.StreamEnd
import com.ditchoom.quic.StreamOpened
import com.ditchoom.quic.StreamReceived
import com.ditchoom.quic.StreamWritten
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.write
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Pass
import com.ditchoom.tcp.Tcp
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SocketObserved
import com.ditchoom.transport.TextCodec
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * What a QUIC connection tells of one exchange at Debug, from both ends: each fact belongs to the layer of the connection it is
 * about, the stream's bytes and FIN are told where they were received, delivered and written, a fact made on a loop's pass says
 * which, and nothing a peer or the app owns (payload, connection ids, addresses) is in any fact.
 */
@OptIn(InternalSocketApi::class)
class QuicFactsTests {
    private class Tap {
        val seen = Channel<Observed>(Channel.UNLIMITED)
        val observer = Observer { seen.trySend(it) }

        /** Every fact told up to and including the first [QuicEnded]. */
        suspend fun untilEnded(): List<Observed> =
            withTimeout(WAIT) {
                val all = ArrayList<Observed>()
                while (true) {
                    val fact = seen.receive()
                    all += fact
                    if (fact is QuicEnded) break
                }
                all
            }
    }

    private class Exchange(
        val server: List<Observed>,
        val client: List<Observed>,
        val clientIds: Set<String>,
    )

    private fun exchange(): Exchange {
        var out: Exchange? = null
        recordedBlocking {
            val serverTap = Tap()
            val clientTap = Tap()
            val ids = HashSet<String>()
            // The client closes only once the server's read returned: the delivery is told before the connection is over.
            val read = CompletableDeferred<Unit>()
            bindQuic(
                Quiche,
                BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                ALPN,
                platformTlsConfig(),
                options.forServer(),
                config = TransportConfig.Default.observe(AllLayers.Debug, serverTap.observer),
            ) {
                val serving =
                    launch {
                        serve {
                            acceptEachStream {
                                val receive =
                                    when (val incoming: QuicIncomingStream = this) {
                                        is QuicStream -> incoming.receive
                                        is QuicReceiveStream -> incoming
                                    }
                                receive.read(TextCodec) { text: String -> text }
                                read.complete(Unit)
                            }
                            awaitEnd()
                        }
                    }
                connectQuic(
                    Quiche,
                    Dial(LOOPBACK, port),
                    ALPN,
                    options,
                    TransportConfig.Default.observe(AllLayers.Debug, clientTap.observer),
                ) {
                    ids += identity.session.toString()
                    ids += identity.wire.toString()
                    val stream = open().getOrElse { fail("no stream: $it") }
                    stream.send.write(PAYLOAD, TextCodec, SendEnd.Finish)
                    read.await()
                }.orReturn { fail("not connected: $it") }
                out = Exchange(serverTap.untilEnded(), clientTap.untilEnded(), ids)
                serving.cancel()
            }.orReturn { fail("not bound: $it") }
        }
        return out ?: fail("no exchange")
    }

    @Test
    fun aQuicConnectionsFactsAreQuicsAndNeverTcps() {
        val seen = exchange()
        for (fact in seen.server + seen.client) {
            assertFalse(fact is SocketObserved, "a QUIC connection's fact is not a TCP one: $fact")
            assertFalse(Tcp.covers(fact), "Tcp shows no fact of a QUIC connection: $fact")
        }
        assertTrue(seen.server.any { Quic.covers(it) } && seen.client.any { Quic.covers(it) })
    }

    @Test
    fun theServersStreamIsToldFromItsOpenToItsDeliveredFin() {
        val seen = exchange().server
        val opened = seen.filterIsInstance<StreamOpened>().single { it.by == Doer.Peer }
        val received = seen.filterIsInstance<StreamReceived>().filter { it.at == opened.at }
        val delivered = seen.filterIsInstance<StreamDelivered>().filter { it.at == opened.at }
        assertTrue(received.any { (it.end == StreamEnd.Fin) }, "the FIN came in: $received")
        assertTrue(delivered.any { (it.end == StreamEnd.Fin) }, "and went to the app with it: $delivered")
        // The codec frames the text with its length: more bytes than the text, and the app got every one that quiche gave.
        val came = received.sumOf { it.bytes.inWholeBytes }
        assertTrue(came >= PAYLOAD.length, "$came bytes came in")
        assertEquals(came, delivered.sumOf { it.bytes.inWholeBytes })
        println("SERVER STREAM FACTS\n" + seen.filter { it.at.toString().contains("/s") || it is ConnectionOver }.joinToString("\n"))
    }

    @Test
    fun theClientsWriteIsToldWithItsFin() {
        val client = exchange().client
        println("CLIENT FACTS\n" + client.joinToString("\n"))
        val written = client.filterIsInstance<StreamWritten>()
        assertTrue(written.any { (it.end == StreamEnd.Fin) && it.taken == it.offered }, "the write that ended the stream: $written")
    }

    @Test
    fun datagramsAndTheHandshakeAreToldOnTheLoopsPass() {
        val server = exchange().server
        val datagrams = server.filter { it is DatagramReceived || it is DatagramSent }
        assertTrue(datagrams.isNotEmpty())
        // A fact made by the loop says which of its passes: the data, the FIN and the close of one pass share a number.
        assertTrue(
            datagrams.all { it.pass is Pass.On },
            "every datagram fact was made on a pass: ${datagrams.filter { it.pass !is Pass.On }}",
        )
        val established = server.filterIsInstance<HandshakeStepTaken>().single { it.milestone == HandshakeMilestone.Established }
        assertIs<Pass.On>(established.pass)
    }

    @Test
    fun noFactHoldsThePayloadAnIdOrAnAddress() {
        val seen = exchange()
        for (fact in seen.server + seen.client) {
            val text = fact.toString()
            assertFalse(PAYLOAD in text, "payload in $text")
            // The connect's own phases name the address dialled, as the connect facts of every layer do; the facts of the
            // connection's life never name one: a path is its family, port and a tag.
            val connectOwn = fact is QuicPhaseStarted || fact is QuicPhaseEnded || fact is QuicConnected
            if (!connectOwn) assertFalse("127.0.0.1" in text || "::1" in text, "an address in $text")
            for (id in seen.clientIds) assertFalse(id.length >= 8 && id in text, "a connection id in $text")
        }
    }

    @Test
    fun aConnectionOverIsToldOnceWithWhatItStillHeld() {
        val over = exchange().server.filterIsInstance<ConnectionOver>()
        assertEquals(1, over.size, "told once: $over")
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val PAYLOAD = "SECRET-PAYLOAD-0123456789"
        val ALPN = Alpn("test")
        val WAIT = 10.seconds
        val options =
            QuicClientOptions.Default
                .withCertificateCheck(
                    QuicCertificateCheck.Skipped,
                ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
    }
}
