@file:OptIn(ExperimentalDatagramApi::class, InternalIoApi::class, ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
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
import com.ditchoom.io.InternalIoApi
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
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.core.edge.CarriedPair
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.clocks
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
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
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * An address at a proxy over real quiche on a virtual clock ([VirtualPair]): the client behind it and the proxy talk over a link that loses,
 * delays and reorders, and whoever writes to the public socket is the test, or a second pair of QUIC ends whose server is the client's.
 */
class UdpRelayVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.minutes) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withDatagrams(DatagramSupport.Enabled())
            .withIncomingStreams(IncomingStreams.Accept())

    private val port = Port(RELAY_PORT)
    private val giving =
        UdpRelayUse
            .On(UdpRelayAddress.V4(AT_PROXY), UdpRelayPorts(port, port)) { UdpTunnelAdmit.Allow }
            // All of a test's senders knock at the same moment.
            .withLimits(UdpRelayLimits.Default.withNewSendersPerSecond(1_000))

    /** An address of the pair's client at its server, whose public socket is [door]. */
    private fun relayed(
        door: ScriptedDoor,
        seed: Long = 1L,
        lossy: Boolean = false,
        body: suspend CoroutineScope.(VirtualPair, UdpRelayChannel) -> Unit,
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
        val serving =
            launch {
                serveHttp3(
                    QuicLink(server, config),
                    config,
                    Http3Told(http3 = H3ServerSettings.Default.withUdpProxy(UdpProxyUse.On { UdpTunnelAdmit.Allow }.withRelay(giving))),
                    relayOpener = OpensDoors(door),
                    onRequest = { respond(h3Head(Status(200))) },
                )
            }
        val opened = CompletableDeferred<UdpRelayChannel>()
        val holding =
            launch {
                client.overHttp3(config) {
                    opened.complete(openUdpRelay(UdpRelayRequest(PROXY)).getOrElse { fail("no address: $it") })
                    awaitCancellation()
                }
            }
        pair.runUntil(within = 60.seconds) { opened.isCompleted }
        val relay = opened.await()
        assertEquals(SocketAddress(AT_PROXY, port), relay.localAddress)
        pair.runFor(500.milliseconds)
        body(pair, relay)
        holding.cancel()
        serving.cancel()
    }

    /** Many senders at once, over a link that loses and reorders what says whom a context stands for: nobody ever gets another's words. */
    @Test
    fun everybodyGetsTheirOwnAnswersOverABadLink() {
        val door = ScriptedDoor()
        relayed(door, seed = 11L, lossy = true) { pair, relay ->
            val all = List(20) { at("8.8.8.8", 1_000 + it) }
            val reading =
                launch {
                    relay
                        .receiveEach { datagram ->
                            val words = taken(datagram.payload)
                            assertEquals(datagram.peer.port.number - 1_000, words[0], "it names its sender")
                            relay.send(datagram.peer, wired(words)).let { }
                        }.let { }
                }
            repeat(ROUNDS) { round ->
                for ((i, one) in all.withIndex()) door.arrive(one, listOf(i, round))
                pair.runFor(20.milliseconds)
            }
            pair.runFor(1.seconds)
            for ((to, words) in door.sent) assertEquals(to.port.number - 1_000, words[0], "and is answered itself")
            val sent = ROUNDS * all.size
            assertTrue(door.sent.size in sent * 80 / 100 until sent, "${door.sent.size} of $sent answers, and a lost one is not sent again")
            reading.cancel()
            relay.close()
            pair.runFor(1.seconds)
        }
    }

    /** A whole QUIC connection from outside to a server that has no address of its own: its handshake and an echo of 200,000 octets. */
    @Test
    fun aQuicServerBehindTheRelayIsReached() = quicFromOutside(lossy = false)

    @Test
    fun aQuicServerBehindTheRelayIsReachedOverABadLink() = quicFromOutside(lossy = true)

    private fun quicFromOutside(lossy: Boolean) {
        val door = ScriptedDoor()
        relayed(door, seed = 5L, lossy = lossy) { pair, relay ->
            val inner =
                CarriedPair.open(
                    pair,
                    options.withMaxUdpPayloadSize(1_200.bytes).withDatagrams(DatagramSupport.Disabled),
                    fromClient = { bytes -> door.arrive(BEN, bytes.map { it.toInt() and 0xFF }) },
                    fromServer = { bytes -> relay.send(BEN, wired(bytes.map { it.toInt() and 0xFF })).let { } },
                )
            door.onSend = { to, bytes ->
                assertEquals(BEN, to)
                inner.toClient(ByteArray(bytes.size) { bytes[it].toByte() })
            }
            val reading =
                launch {
                    relay
                        .receiveEach { datagram ->
                            val bytes = taken(datagram.payload)
                            inner.toServer(ByteArray(bytes.size) { bytes[it].toByte() })
                        }.let { }
                }
            val serving =
                launch {
                    inner.accept().acceptEachStream {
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
            val text = "relays".repeat(200_000 / 6)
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
            assertEquals(0, relay.counts.sendsTooBig, "1,200 inside fits a path of 1,452")
            assertTrue(door.sent.size > 150, "it all went through the proxy: ${door.sent.size}")
            asking.join()
            serving.cancel()
            reading.cancel()
            inner.close()
            relay.close()
            // In steps: the many datagrams still under way each wake the pair, and a run is allowed the wakes of what is sent in it.
            repeat(500) { pair.runFor(1.milliseconds) }
        }
    }

    private fun textBuffer(text: String): PlatformBuffer =
        BufferFactory.deterministic().allocate(text.length.bytes).apply {
            writeText(text, Utf8.Strict)
            resetForRead()
        }

    private companion object {
        const val ROUNDS = 40
    }
}
