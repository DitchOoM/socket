@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.http.h3.DatagramQueueBoundOf
import com.ditchoom.http.h3.FakeDatagrams
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.carried
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a session's datagrams allocate, per datagram: nothing to route one to a lent receiver or into the session's slot
 * ring, nothing to send one on a real connection, and only `receive`'s answer to take one from the ring. Each round feeds
 * or sends a batch, and the smallest of the rounds is asserted (a C2 compile request can charge string resolution to the
 * thread in one round, never in all).
 */
class WebTransportDatagramAllocationTest {
    @Test
    fun aDatagramLentToADirectReceiverAllocatesNothing() {
        val lent: PlatformBuffer = BufferFactory.Default.allocate(32.bytes)
        repeat(32) { lent.writeByte(it.toByte()) }
        lent.resetForRead()
        val feed = RepeatingDatagrams(lent)
        val link = QuicLink(FakeQuicConnection(datagrams = feed), TransportConfig.Default)
        val demux =
            WebTransportDatagramDemux(link, BufferFactory.Default)
        val table = WebTransportSessions(WebTransportSessionLimit.WithoutFlowControl, link)
        val core = (table.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session.also { it.opened() }
        var seen = 0L
        demux.registerDirect(core, link.carried()) { seen += remaining }
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().threadId()

        val perRound =
            recordedBlocking {
                (1..WARM_UP).forEach { demux.run() }
                (1..ROUNDS).map {
                    val before = threads.getThreadAllocatedBytes(id)
                    demux.run()
                    threads.getThreadAllocatedBytes(id) - before
                }
            }
        val smallest = perRound.min()
        println("[webtransport datagram demux allocation] smallest of $ROUNDS rounds: $smallest bytes for $PER_ROUND datagrams")
        assertEquals(PER_ROUND.toLong() * (ROUNDS + WARM_UP) * 31, seen)
        assertTrue(smallest < PER_ROUND, "routing allocated $smallest bytes over $PER_ROUND datagrams: more than one byte each")
    }

    /**
     * Queued receive: each datagram is copied into the session's slot ring and lent to `receive`'s block from there. The
     * answer is a value class over the block's value: with a block that returns a reference ([Unit] here), a datagram
     * costs nothing.
     */
    @Test
    fun aDatagramQueuedAndReceivedAllocatesNothing() {
        val feed = RepeatingDatagrams(datagramOf(QUEUED_PAYLOAD))
        val link = QuicLink(FakeQuicConnection(datagrams = feed), TransportConfig.Default)
        val demux =
            WebTransportDatagramDemux(link, BufferFactory.Default)
        val table = WebTransportSessions(WebTransportSessionLimit.WithoutFlowControl, link)
        val core = (table.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session.also { it.opened() }
        val bound = (DatagramQueueBound.of(PER_ROUND) as DatagramQueueBoundOf.Made).bound
        val queued = demux.registerQueued(core, link.carried(), bound)
        var seen = 0L
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().threadId()

        val perRound =
            recordedBlocking {
                // One handler for the whole run, as a receive loop holds one: a datagram is a step, and a step allocates nothing.
                val handler = DatagramHandler { seen += it.payload.remaining }
                repeat(WARM_UP) {
                    demux.run()
                    repeat(PER_ROUND) { assertSame(ReceiveStep.Delivered, queued.receiveStep(handler)) }
                }
                (1..ROUNDS).map {
                    val before = threads.getThreadAllocatedBytes(id)
                    demux.run()
                    repeat(PER_ROUND) { queued.receiveStep(handler) }
                    threads.getThreadAllocatedBytes(id) - before
                }
            }
        val smallest = perRound.min()
        println("[webtransport queued receive allocation] $PER_ROUND datagrams per round: ${perRound.joinToString()} B")
        assertEquals(PER_ROUND.toLong() * (ROUNDS + WARM_UP) * QUEUED_PAYLOAD, seen)
        assertEquals(0L, queued.dropped)
        assertTrue(
            smallest <= RUN_BYTES,
            "queue and receive allocated $smallest bytes over $PER_ROUND datagrams: more than the $RUN_BYTES a run itself costs, rounds ${perRound.joinToString()} B",
        )
    }

    /** A full ring overwrites its oldest: routing into it allocates nothing either. */
    @Test
    fun aDatagramOverwritingTheOldestInAFullRingAllocatesNothing() {
        val feed = RepeatingDatagrams(datagramOf(QUEUED_PAYLOAD))
        val link = QuicLink(FakeQuicConnection(datagrams = feed), TransportConfig.Default)
        val demux =
            WebTransportDatagramDemux(link, BufferFactory.Default)
        val table = WebTransportSessions(WebTransportSessionLimit.WithoutFlowControl, link)
        val core = (table.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session.also { it.opened() }
        val queued = demux.registerQueued(core, link.carried())
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().threadId()

        val perRound =
            recordedBlocking {
                repeat(WARM_UP) { demux.run() }
                (1..ROUNDS).map {
                    val before = threads.getThreadAllocatedBytes(id)
                    demux.run()
                    threads.getThreadAllocatedBytes(id) - before
                }
            }
        val smallest = perRound.min()
        println("[webtransport full ring allocation] $PER_ROUND datagrams per round: ${perRound.joinToString()} B")
        assertEquals(PER_ROUND.toLong() * (ROUNDS + WARM_UP) - DatagramQueueBound.Default.datagrams, queued.dropped)
        assertTrue(smallest < PER_ROUND, "overwriting allocated $smallest bytes over $PER_ROUND datagrams: more than one byte each")
    }

    /** A session's datagram sent on a real connection: the id and payload are encoded straight into the core's send slot. */
    @Test
    fun aDatagramSentOnASessionAllocatesNothing() =
        recordedBlocking {
            withTimeout(60.seconds) {
                val options =
                    QuicOptions.Default
                        .withPeerVerification(PeerVerification.Skipped)
                        .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
                        .withDatagrams(DatagramSupport.Enabled())
                connectionScope {
                    val listener =
                        bindQuic(
                            Quiche,
                            BindTo.loopback(LocalPort.Ephemeral),
                            Alpn("w1"),
                            tlsConfig(),
                            options,
                        ).getOrElse { fail("not serving: $it") }
                    val done = CompletableDeferred<Unit>()
                    val serving = launch { listener.serve { done.await() } }
                    try {
                        val perRound =
                            connectQuic(Quiche, Dial("127.0.0.1", listener.port), Alpn("w1"), options) {
                                val connection = this
                                val link = QuicLink(connection, TransportConfig.Default)
                                val demux = WebTransportDatagramDemux(link, link.bufferFactory)
                                val table = WebTransportSessions(WebTransportSessionLimit.WithoutFlowControl, link)
                                val core = (table.admit(QuicStreamId(4)) as SessionAdmit.Admitted).session.also { it.opened() }
                                val session = demux.registerQueued(core, link.carried())
                                val payload = BufferPool.io.allocate(SENT_PAYLOAD.bytes)
                                repeat(SENT_PAYLOAD) { payload.writeByte(it.toByte()) }
                                payload.resetForRead()
                                val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                                val id = Thread.currentThread().threadId()
                                var sent = 0
                                val rounds =
                                    (1..WARM_UP + SEND_ROUNDS).map {
                                        val before = threads.getThreadAllocatedBytes(id)
                                        repeat(SENDS) {
                                            if (session.send(payload) === DatagramSend.Sent) sent++
                                        }
                                        val after = threads.getThreadAllocatedBytes(id)
                                        delay(20.milliseconds)
                                        after - before
                                    }
                                assertTrue(sent > 0, "nothing was sent")
                                rounds.drop(WARM_UP)
                            }.getOrElse { fail("not connected: $it") }
                        val smallest = perRound.min()
                        println("[webtransport datagram send allocation] $SENDS sends per round: ${perRound.joinToString()} B")
                        assertEquals(0L, smallest, "$SENDS session sends, rounds ${perRound.joinToString()} B")
                    } finally {
                        done.complete(Unit)
                        serving.cancel()
                    }
                }
            }
        }

    private fun datagramOf(payload: Int): PlatformBuffer {
        val datagram = BufferFactory.Default.allocate((payload + 1).bytes)
        datagram.writeByte(0) // quarter 0: session 0
        repeat(payload) { datagram.writeByte(it.toByte()) }
        datagram.resetForRead()
        return datagram
    }

    private fun tlsConfig(): QuicTlsConfig {
        fun path(name: String) =
            java.io
                .File((this::class.java.classLoader.getResource("certs/$name") ?: error("Test cert not found: certs/$name")).toURI())
                .absolutePath
        return QuicTlsConfig.of(path("cert.crt"), path("cert.key"))
    }

    /** Lends [datagram] [PER_ROUND] times, rewound each time, then answers closed and starts over: the core's one buffer. */
    private class RepeatingDatagrams(
        private val datagram: PlatformBuffer,
    ) : FakeDatagrams() {
        private var lentThisRound = 0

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

    private companion object {
        const val PER_ROUND = 20_000

        /** What one `demux.run()` itself allocates, whatever it carries: its receive loop. Over it, a datagram would be costing. */
        const val RUN_BYTES = 512L
        const val ROUNDS = 8
        const val WARM_UP = 3
        const val QUEUED_PAYLOAD = 31
        const val SENT_PAYLOAD = 64
        const val SENDS = 64

        /** The real connection's loop runs beside the sender, and a round can share its allocation: more rounds than the fakes. */
        const val SEND_ROUNDS = 16
    }
}
