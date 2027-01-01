@file:OptIn(
    ExperimentalDatagramApi::class,
    InternalIoApi::class,
    ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Status
import com.ditchoom.http.h3.Http3Alpn
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.H3ServerSettings
import com.ditchoom.http.h3.server.Http3Told
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.http.h3.webtransport.taken
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.io.retainAll
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.core.edge.CarriedPair
import com.ditchoom.quic.quiche.core.edge.End
import com.ditchoom.quic.quiche.core.edge.REHOME_NETWORK
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.clocks
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.quiche.core.edge.rehome
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.outcome.End as Ending

/**
 * UDP tunnels over real quiche on a virtual clock ([VirtualPair]): a client and a proxy that talk HTTP/3 over a link that loses, delays and
 * reorders, on one thread. What the proxy sends on goes to a target the test scripts, or to a second pair of QUIC ends inside the tunnel.
 */
class UdpTunnelVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.minutes) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withDatagrams(DatagramSupport.Enabled())
            .withIncomingStreams(IncomingStreams.Accept())

    /** The two ends of the connection of the tunnel made last. */
    private val ends = HashMap<End, QuicConnection>()

    /** A tunnel from the pair's client through its server to [target]. */
    private fun tunnelled(
        seed: Long = 1L,
        lossy: Boolean = false,
        options: QuicClientOptions = this.options,
        use: UdpProxyUse = UdpProxyUse.On { UdpTunnelAdmit.Allow },
        target: ScriptedTarget = ScriptedTarget(),
        waits: ServerWaits = ServerWaits.Default,
        body: suspend CoroutineScope.(VirtualPair, UdpTunnel) -> Unit,
    ) = VirtualPair.with(
        options,
        oneWay = 20.milliseconds,
        linkSeed = seed,
        network = {
            if (lossy) {
                both {
                    delay(0.milliseconds, jitter = 15.milliseconds)
                    drop(probability = 0.03)
                    duplicate(probability = 0.03)
                }
            }
        },
    ) { pair ->
        val config =
            TransportConfig.Default
                .withBufferFactory(leakedMemory())
                .withClocks(pair.clocks())
                .withWorkers(Dispatchers.Unconfined)
                .withEndWork(currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher)
        val accepted = async { pair.accept() }
        pair.runUntil(within = 60.seconds) { accepted.isCompleted }
        val server = accepted.await().public()
        val client = pair.client.connection.public()
        ends[End.Server] = server
        ends[End.Client] = client
        val serving =
            launch {
                serveHttp3(
                    QuicLink(server, config),
                    config,
                    Http3Told(waits, http3 = H3ServerSettings.Default.withUdpProxy(use)),
                    opener = OpensTarget(target),
                    onRequest = { respond(h3Head(Status(200))) },
                )
            }
        var tunnel: UdpTunnel? = null
        val holding =
            launch {
                client.overHttp3(config) {
                    tunnel = openUdpTunnel(UdpTunnelRequest(PROXY, Dial("192.0.2.6", 443))).getOrElse { fail("no tunnel: $it") }
                    awaitCancellation()
                }
            }
        pair.runUntil(within = 60.seconds) { tunnel != null }
        body(pair, checkNotNull(tunnel))
        holding.cancel()
        serving.cancel()
    }

    @Test
    fun whatArrivesOverABadLinkIsWholeAndNothingIsHeldForWhatDoesNot() {
        val target = ScriptedTarget()
        tunnelled(seed = 11L, lossy = true, target = target) { pair, tunnel ->
            val back = mutableListOf<List<Int>>()
            val reading = launch { tunnel.receiveEach { back += taken(it.payload) }.let { } }
            repeat(COUNT) { n ->
                assertEquals(DatagramSend.Sent, tunnel.send(wired(numbered(n))))
                target.arrive(numbered(n))
                pair.runFor(5.milliseconds)
            }
            pair.runFor(1.seconds)
            for ((way, got) in listOf("out" to target.sent.toList(), "back" to back.toList())) {
                assertEquals(got.size, got.toSet().size, "$way: QUIC delivers a DATAGRAM frame once")
                assertTrue(got.all { it == numbered(it[0] * 256 + it[1]) }, "$way: each is whole")
                assertTrue(got.size in COUNT * 85 / 100 until COUNT, "$way: ${got.size} of $COUNT, and a lost one is not sent again")
                assertTrue(got != got.sortedBy { it[0] * 256 + it[1] }, "$way: some overtook others")
            }
            reading.cancel()
            tunnel.close()
            pair.runFor(1.seconds)
        }
    }

    /** A tunnel is a request that lasts: the connection that carries one is not idle, however quiet it is. QUIC's own idle timeout is an hour here. */
    @Test
    fun aQuietTunnelKeepsItsConnection() {
        val hour = (IdleTimeout.After.of(1.hours) as IdleTimeout.After.Made.Ok).timeout
        tunnelled(options = options.withIdleTimeout(hour), waits = ServerWaits.Default.withIdle(5.seconds)) { pair, tunnel ->
            val over = launch { ends.getValue(End.Client).awaitEnd().let { } }
            pair.runFor(60.seconds)
            assertFalse(over.isCompleted, "a tunnel is on it")
            tunnel.close()
            pair.runFor(4.seconds)
            assertFalse(over.isCompleted, "the wait begins with the tunnel's end")
            pair.runFor(3.seconds)
            assertTrue(over.isCompleted, "no request is on it")
        }
    }

    /** What a UDP payload costs around it: the QUIC packet, the frame and the two ids. */
    @Test
    fun aPayloadCostsFortyTwoOctetsAround() {
        val sizes = mutableMapOf<Int, ByteCount>()
        for (outer in listOf(1_200, 1_240, 1_452)) {
            tunnelled(options = options.withMaxUdpPayloadSize(outer.bytes)) { pair, tunnel ->
                sizes[outer] = tunnel.maxPayload
                val before = pair.now()
                val full = wired(List(tunnel.maxPayload.inWholeBytes.toInt()) { 1 })
                assertEquals(DatagramSend.Sent, tunnel.send(full), "a payload of maxPayload goes")
                pair.runFor(200.milliseconds)
                assertTrue(pair.sentBy(End.Client, before).maxOf { it.bytes.size } <= outer, "and never in a larger packet")
                tunnel.close()
                pair.runFor(1.seconds)
            }
        }
        println("[udp tunnel overhead] outer packet to largest payload: ${sizes.mapValues { it.value.inWholeBytes }}")
        // So QUIC inside, whose first packets have 1,200 octets, needs a path that carries UDP payloads of 1,242.
        assertEquals(mapOf(1_200 to 1_158.bytes, 1_240 to 1_198.bytes, 1_452 to 1_410.bytes), sizes)
    }

    @Test
    fun aProxyThatDiesEndsTheTunnelWithTheConnection() =
        tunnelled(
            options = options.withIdleTimeout((IdleTimeout.After.of(20.seconds) as IdleTimeout.After.Made.Ok).timeout),
        ) { pair, tunnel ->
            // Nothing of the proxy arrives from here on: to its client that is a proxy that died.
            pair.hold(End.Server)
            val end = async { tunnel.awaitEnd() }
            tunnel.send(wired(listOf(1))).let { }
            pair.runUntil(within = 60.seconds) { end.isCompleted }
            assertIs<Ending.Lost>(end.await())
            assertEquals(DatagramSend.Dropped.Closed, tunnel.send(wired(listOf(1))))
        }

    @Test
    fun anIdleProxyEndsTheTunnelAndTheConnectionGoesOn() =
        tunnelled { pair, tunnel ->
            val end = async { tunnel.awaitEnd() }
            pair.runFor(119.seconds)
            assertTrue(tunnel.isOpen)
            pair.runUntil(within = 3.seconds) { end.isCompleted }
            assertEquals<Ending>(Ending.PeerFinished, end.await())
        }

    /** The client changes its network: the connection moves, and the tunnel with its socket at the proxy stays, so the target sees nothing of it. */
    @Test
    fun aClientThatMovesKeepsItsTunnel() {
        val target = ScriptedTarget()
        tunnelled(target = target) { pair, tunnel ->
            val back = mutableListOf<List<Int>>()
            val reading = launch { tunnel.receiveEach { back += taken(it.payload) }.let { } }
            val before = pair.clientPort()
            pair.rehome()
            pair.client.parts.reopen(PeerKey.v4(0, 0L), RttPrior.CONFIGURED, REHOME_NETWORK)
            pair.runUntil(within = 5.seconds) { pair.clientPort() != before }
            assertEquals(DatagramSend.Sent, tunnel.send(wired(numbered(1))))
            pair.runFor(200.milliseconds)
            target.arrive(numbered(2))
            pair.runFor(200.milliseconds)
            assertEquals(listOf(numbered(1)), target.sent.toList())
            assertEquals(listOf(numbered(2)), back.toList())
            assertTrue(!target.closed, "one socket for the whole tunnel")
            reading.cancel()
            tunnel.close()
            pair.runFor(1.seconds)
        }
    }

    /** Either end's graceful close ends the tunnel with a FIN rather than wait for it: it has no end of its own. */
    @Test
    fun aGracefulCloseOfEitherEndEndsTheTunnel() {
        for (who in End.entries) {
            tunnelled { pair, tunnel ->
                val end = async { tunnel.awaitEnd() }
                val connection = checkNotNull(ends[who])
                val from = pair.now()
                val closing = launch { connection.close(within = 30.seconds).let { } }
                pair.runUntil(within = 60.seconds) { closing.isCompleted && end.isCompleted }
                val wanted: Ending = if (who == End.Client) Ending.WeFinished else Ending.PeerFinished
                assertEquals(wanted, end.await(), "$who closed")
                assertTrue((pair.now() - from).nanoseconds < 5.seconds, "$who's close waited for the tunnel")
            }
        }
    }

    /** A whole QUIC connection inside the tunnel, on the same virtual clock: its handshake and an echo of 200,000 octets over a lossy link. */
    @Test
    fun quicRunsInsideTheTunnel() = quicInside(lossy = false)

    @Test
    fun quicRunsInsideTheTunnelOverABadLink() = quicInside(lossy = true)

    private fun quicInside(lossy: Boolean) {
        val target = ScriptedTarget()
        tunnelled(seed = 5L, lossy = lossy, target = target) { pair, tunnel ->
            val inner =
                CarriedPair.open(
                    pair,
                    options.withMaxUdpPayloadSize(1_200.bytes).withDatagrams(DatagramSupport.Disabled),
                    fromClient = { bytes -> tunnel.send(wired(bytes.map { it.toInt() and 0xFF })).let { } },
                    fromServer = { bytes -> target.arrive(bytes.map { it.toInt() and 0xFF }) },
                )
            target.onSend = { bytes -> inner.toServer(ByteArray(bytes.size) { bytes[it].toByte() }) }
            val reading =
                launch {
                    tunnel
                        .receiveEach { datagram ->
                            val bytes = taken(datagram.payload)
                            inner.toClient(ByteArray(bytes.size) { bytes[it].toByte() })
                        }.let { }
                }
            val serving =
                launch {
                    val connection = inner.accept()
                    connection.acceptEachStream {
                        val stream = this as QuicStream
                        val asked =
                            stream.receive
                                .retainAll(1.MiB)
                                .orReturn { return@acceptEachStream }
                                .use { it.contiguous() }
                        stream.send.seam
                            .write(asked, SendEnd.Finish)
                            .let { }
                        asked.freeIfNeeded()
                    }
                }
            val text = "tunnel".repeat(200_000 / 6)
            var back = ""
            val asking =
                launch {
                    back =
                        inner
                            .client()
                            .openStream {
                                val sent = textBuffer(text)
                                send.seam.write(sent, SendEnd.Finish).let { }
                                sent.freeIfNeeded()
                                val answer = receive.retainAll(1.MiB).orReturn { fail("no answer: $it") }.use { it.contiguous() }
                                answer.readText(answer.remaining()).also { answer.freeIfNeeded() }
                            }.getOrElse { fail("no stream: $it") }
                }
            inner.runUntil(120.seconds) { back.isNotEmpty() }
            assertEquals(text, back)
            assertEquals(0, tunnel.counts.sendsTooBig, "1,200 inside fits a path of 1,452")
            assertTrue(target.sent.size > 150, "it all went through the proxy: ${target.sent.size}")
            asking.join()
            serving.cancel()
            reading.cancel()
            inner.close()
            tunnel.close()
            // In steps: the many datagrams still under way each wake the pair, and a run is allowed the wakes of what is sent in it.
            repeat(500) { pair.runFor(1.milliseconds) }
        }
    }

    private fun textBuffer(text: String): PlatformBuffer =
        BufferFactory.deterministic().allocate(text.length.bytes).apply {
            writeText(text, Utf8.Strict)
            resetForRead()
        }

    private fun numbered(n: Int): List<Int> = listOf(n / 256, n % 256) + List(50 + n % 300) { (it + n) and 0xFF }

    private companion object {
        const val COUNT = 400
    }
}
