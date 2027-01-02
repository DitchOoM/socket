@file:OptIn(ExperimentalDatagramApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.http.h3.CapsuleTaken
import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.http.h3.DatagramQueueBoundOf
import com.ditchoom.http.h3.FakeDatagrams
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.carried
import com.ditchoom.http.h3.server.RelayListener
import com.ditchoom.http.h3.server.RelaySender
import com.ditchoom.http.h3.server.RelaySent
import com.ditchoom.http.h3.server.RelaySocket
import com.ditchoom.http.h3.server.RelayVerdict
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.datagram.DatagramSendOptions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What a tunnel's own code allocates per datagram, either way and at either end: nothing. The smallest of the rounds is asserted. */
class UdpTunnelDatagramAllocationTest {
    private val request = UdpTunnelRequest(PROXY, com.ditchoom.address.Dial("192.0.2.6", 443))

    @Test
    fun aDatagramReceivedOutOfATunnelAllocatesNothing() {
        val link = QuicLink(FakeQuicConnection(datagrams = Repeating(datagram())), TransportConfig.Default)
        val inbox =
            TunnelInbox(request.target, (DatagramQueueBound.of(PER_ROUND) as DatagramQueueBoundOf.Made).bound, BufferFactory.Default)
        val core = UdpTunnelCore(link, QuicStreamId(0), link.carried(), inbox).also { it.begin() }
        val tunnel = UdpTunnel(core, inbox, request.target, link.clock)
        var seen = 0L
        val handler = DatagramHandler { seen += it.payload.remaining }
        val smallest =
            smallestRound("receive") {
                link.datagramRoutes.run()
                repeat(PER_ROUND) { check(tunnel.receiveStep(handler) === ReceiveStep.Delivered) }
            }
        assertEquals(PER_ROUND.toLong() * RUNS * PAYLOAD, seen)
        assertEquals(PER_ROUND.toLong() * RUNS, tunnel.counts.received)
        assertTrue(smallest <= RUN_BYTES, "receiving allocated $smallest bytes over $PER_ROUND datagrams")
    }

    @Test
    fun aDatagramSentIntoATunnelAllocatesNothing() {
        val link = QuicLink(FakeQuicConnection(datagrams = Swallows()), TransportConfig.Default)
        val inbox = TunnelInbox(request.target, DatagramQueueBound.Default, BufferFactory.Default)
        val core = UdpTunnelCore(link, QuicStreamId(0), link.carried(), inbox).also { it.begin() }
        val tunnel = UdpTunnel(core, inbox, request.target, link.clock)
        val payload = datagram()
        val smallest =
            smallestRound("send") {
                repeat(PER_ROUND) {
                    payload.position(0)
                    check(tunnel.send(payload) === DatagramSend.Sent)
                }
            }
        assertSame(DatagramSend.Sent, tunnel.send(payload))
        assertTrue(smallest <= RUN_BYTES, "sending allocated $smallest bytes over $PER_ROUND datagrams")
    }

    /** At a client's end of a relay: a sender that names itself, one that has a context, and an answer to each. */
    @Test
    fun aDatagramOfARelayAllocatesNothingAtItsClient() {
        for (context in listOf(naming(2), listOf(1))) {
            val link = QuicLink(FakeQuicConnection(datagrams = Repeating(datagram(listOf(0) + context))), TransportConfig.Default)
            val inbox = RelayInbox(0, (DatagramQueueBound.of(PER_ROUND) as DatagramQueueBoundOf.Made).bound, BufferFactory.Default)
            val core = TunnelCore(link, QuicStreamId(0), link.carried(), inbox).also { it.begin() }
            inbox.begin()
            val relay = UdpRelayChannel(core, inbox, BEN, emptyList(), link.clock)
            if (context.size == 1) check(inbox.held(wired(assign(1, BEN))) === CapsuleTaken.GoOn)
            val answer = datagram(emptyList())
            var answered = 0L
            val handler =
                DatagramHandler {
                    answer.position(0)
                    if (relay.send(it.peer, answer) === DatagramSend.Sent) answered++
                }
            val smallest =
                smallestRound("relay's client, ${context.size} octets of context") {
                    link.datagramRoutes.run()
                    repeat(PER_ROUND) { check(relay.receiveStep(handler) === ReceiveStep.Delivered) }
                }
            assertEquals(PER_ROUND.toLong() * RUNS, answered)
            assertTrue(smallest <= RUN_BYTES, "a relay's client allocated $smallest bytes over $PER_ROUND datagrams and answers")
        }
    }

    /** At a proxy's public socket: a datagram of a sender it knows, and an answer to it, found by the address on the wire. */
    @Test
    fun aDatagramOfARelayAllocatesNothingAtItsSocket() {
        val door = RepeatingDoor(datagram(emptyList()))
        val socket =
            RelaySocket(door, UdpRelayLimits.Default, 0, { RelayVerdict.Allowed }, TransportConfig.Default.clock, BufferFactory.Default)
        val answer = datagram(emptyList())
        val at = RelayPeer.keyOf(BEN)
        var answered = 0L
        val answers =
            object : RelayListener {
                override fun mayCall(from: SocketAddress): Boolean = true

                override fun received(
                    sender: RelaySender,
                    payload: ReadBuffer,
                ) {
                    answer.position(0)
                    val to = socket.find(at.hi, RelayPeer.mappedLo(at), at.port, { it }, { error("unknown") })
                    if (socket.send(to, answer) == RelaySent.Sent) answered++
                }

                override fun sender(
                    address: SocketAddress,
                    step: UdpRelaySenderStep,
                ) = Unit

                override fun forgotten(sender: RelaySender) = Unit
            }
        // One is let in first: it is a known sender whose datagrams cost nothing.
        recordedBlocking {
            socket.receive(answers).let { }
            socket.judgeWaiting(answers)
        }
        answered = 0
        val smallest = smallestRound("relay's socket") { socket.receive(answers).let { } }
        assertEquals(PER_ROUND.toLong() * RUNS, answered)
        assertTrue(smallest <= RUN_BYTES, "a relay's socket allocated $smallest bytes over $PER_ROUND datagrams and answers")
    }

    /** What stands in front of a payload of [BEN]'s in the context [id] that names its peer. */
    private fun naming(id: Int): List<Int> = listOf(id) + onWire(BEN)

    @Test
    fun theRateOfAProxyAllocatesNothing() {
        val limits = UdpTunnelLimits.Default
        val rates =
            ratesOf(
                TunnelRateGate(limits.connection.rate),
                TunnelRateGate(limits.client.rate),
                TunnelRateGate(limits.proxy.rate),
                TransportConfig.Default.clock,
            )
        val relay = rates.OfRelay(UdpRelayLimits.Default.rate)
        var goes = 0
        val smallest =
            smallestRound("rate") {
                repeat(PER_ROUND) {
                    if (rates.ask(1_200) == RateAnswer.Goes) goes++
                    if (relay.arriving(1_200) == RateAnswer.Goes) goes++
                    if (relay.leaving(1_200) == RateAnswer.Goes) goes++
                }
            }
        assertTrue(goes > 0)
        assertTrue(smallest <= RUN_BYTES, "asking allocated $smallest bytes over $PER_ROUND datagrams")
    }

    private fun smallestRound(
        what: String,
        round: suspend () -> Unit,
    ): Long =
        recordedBlocking {
            repeat(WARM_UP) { round() }
            val rounds = AllocationWindows.roundsOn(longArrayOf(Thread.currentThread().id), ROUNDS) { round() }.all(0)
            println("[udp tunnel $what allocation] $PER_ROUND datagrams per round: ${rounds.joinToString()} B")
            rounds.min()
        }

    /** Stream 0's datagram: a Quarter Stream ID and a Context ID of zero, then a payload. */
    private fun datagram(ahead: List<Int> = listOf(0, 0)): PlatformBuffer =
        BufferFactory.Default.allocate((PAYLOAD + ahead.size).bytes).apply {
            for (octet in ahead) writeByte(octet.toByte())
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    /** Lends [datagram] [PER_ROUND] times, then answers closed and starts over. */
    private class Repeating(
        private val datagram: PlatformBuffer,
    ) : Swallows() {
        private var lentThisRound = 0

        override val inARow = InlineRun()

        override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
            if (lentThisRound == PER_ROUND) {
                lentThisRound = 0
                return DatagramReceipt.Closed()
            }
            lentThisRound++
            datagram.position(0)
            return lender.lend(datagram, peer, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
        }
    }

    /** A public socket at which [BEN] writes [datagram] [PER_ROUND] times a round. */
    private class RepeatingDoor(
        private val datagram: PlatformBuffer,
    ) : ScriptedDoor() {
        private var lentThisRound = 0

        override fun send(
            to: SocketAddress,
            payload: ReadBuffer,
            options: DatagramSendOptions,
        ): DatagramSend = DatagramSend.Sent

        override val inARow = InlineRun()

        override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
            if (lentThisRound == PER_ROUND) {
                lentThisRound = 0
                return DatagramReceipt.Closed()
            }
            lentThisRound++
            datagram.position(0)
            return lender.lend(datagram, BEN, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
        }
    }

    /** Encodes every datagram into one buffer, as the core encodes into its slot. */
    private open class Swallows : FakeDatagrams() {
        private val slot = BufferFactory.Default.allocate(2_048.bytes)

        override fun <T> send(
            value: T,
            encoder: Encoder<T>,
        ): DatagramSend {
            slot.resetForWrite()
            encoder.encode(slot, value, EncodeContext.Empty)
            return DatagramSend.Sent
        }

        override fun send(payload: ReadBuffer): DatagramSend = DatagramSend.Sent
    }

    private companion object {
        const val PER_ROUND = 20_000
        const val ROUNDS = 8
        const val WARM_UP = 3
        const val RUNS = ROUNDS + WARM_UP
        const val PAYLOAD = 1_200

        /** What a round costs whatever it carries: its coroutines and the reader's loop, as `WebTransportDatagramAllocationTest` counts it. */
        const val RUN_BYTES = 1_024L
    }
}
