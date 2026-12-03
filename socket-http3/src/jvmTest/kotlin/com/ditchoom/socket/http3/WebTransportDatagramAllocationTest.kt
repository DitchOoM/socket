package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.DatagramReceive
import com.ditchoom.socket.quic.DatagramSend
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicDatagramBatch
import com.ditchoom.socket.quic.QuicDatagrams
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.testkit.flight.recordedBlocking
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What the demux allocates to route one datagram to a lent receiver: nothing. Each round feeds [PER_ROUND] datagrams in
 * one batch, as the core hands its queue, and the smallest of [ROUNDS] rounds is asserted (a C2 compile request can charge
 * string resolution to the thread in one round, never in all).
 */
class WebTransportDatagramAllocationTest {
    @Test
    fun aDatagramLentToADirectReceiverAllocatesNothing() {
        val lent: PlatformBuffer = BufferFactory.Default.allocate(32)
        repeat(32) { lent.writeByte(it.toByte()) }
        lent.resetForRead()
        val feed = RepeatingDatagrams(lent)
        val link = QuicLink(FakeQuicConnection(datagrams = feed), TransportConfig())
        val demux =
            WebTransportDatagramDemux(link, BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = BufferFactory.Default))
        val table = WebTransportSessions(WebTransportSessionLimit.WithoutFlowControl, link)
        val core = (table.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session.also { it.opened() }
        var seen = 0L
        demux.registerDirect(core) { seen += it.remaining() }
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

    /** Lends [datagram] [PER_ROUND] times in one batch per receive, rewound each time, then ends: the core's one buffer. */
    private class RepeatingDatagrams(
        private val datagram: PlatformBuffer,
    ) : QuicDatagrams {
        private val end = QuicConnectionEnd.ByPeerTransport(QuicError.NoError)
        private var received = false
        private val batch =
            object : QuicDatagramBatch {
                override val size: Int = PER_ROUND

                override fun get(index: Int): ReadBuffer {
                    datagram.position(0)
                    return datagram
                }
            }

        override fun send(payload: ReadBuffer): DatagramSend = DatagramSend.Sent

        override fun send(
            prefix: ReadBuffer,
            payload: ReadBuffer,
        ): DatagramSend = DatagramSend.Sent

        override fun <T> send(
            value: T,
            encoder: Encoder<T>,
        ): DatagramSend = DatagramSend.Sent

        override suspend fun <R> receive(block: (QuicDatagramBatch) -> R): DatagramReceive<R> {
            if (received) {
                received = false
                return DatagramReceive.NotReceived.Unavailable.ConnectionEnded(end)
            }
            received = true
            return DatagramReceive.Batch(block(batch), PER_ROUND)
        }
    }

    private companion object {
        const val PER_ROUND = 20_000
        const val ROUNDS = 8
        const val WARM_UP = 3
    }
}
