package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.DatagramOptions
import com.ditchoom.socket.quic.DatagramSend
import com.ditchoom.socket.quic.DatagramSupport
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.PeerVerification
import com.ditchoom.socket.quic.PmtuDiscovery
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.core.testing.PerfGates
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A value sent as a datagram is encoded straight into its queue slot, so a send allocates nothing, as a send of bytes
 * does: the smallest of [ROUNDS] rounds of [DEPTH] sends is pinned at 0 B (a C2 compile request can charge one round).
 */
class DatagramValueAllocationTests {
    @Test
    fun aValueSentAsADatagramAllocatesNothing() = measured("value-send", Filler(SMALL))

    /** A size an encoder states as a plain Int is read as an Int, as a [WireSize] is. */
    @Test
    fun aValueWhoseSizeIsStatedAsAnIntAllocatesNothing() = measured("sized-value-send", SizedFiller(SMALL))

    private fun measured(
        name: String,
        encoder: Encoder<Unit>,
    ) = VirtualPair.with(options) { pair ->
        pair.accept()
        val channel = pair.client.connection.coreDatagrams
        repeat(WARM_ROUNDS) {
            while (channel.send(Unit, encoder) === DatagramSend.Sent) Unit
            pair.runFor(100.milliseconds)
        }
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val self = Thread.currentThread().id
        val rounds =
            LongArray(ROUNDS) {
                var sent = 0
                val before = threads.getThreadAllocatedBytes(self)
                while (channel.send(Unit, encoder) === DatagramSend.Sent) sent++
                val after = threads.getThreadAllocatedBytes(self)
                assertEquals(DEPTH, sent, "the queue was empty when the measured sends began")
                pair.runFor(100.milliseconds)
                after - before
            }
        println("[datagram value send allocation, $name] $DEPTH sends: ${rounds.joinToString()} B")
        val perSend = rounds.min().toDouble() / DEPTH
        PerfGates.record(DatagramValueAllocationTests::class.java, name, "caller-bytes", perSend, GATE, "B-per-send")
        assertEquals(0L, rounds.min(), "$DEPTH value sends, rounds ${rounds.joinToString()} B")
    }

    private companion object {
        const val DEPTH = 64
        const val SMALL = 64
        const val WARM_ROUNDS = 3
        const val ROUNDS = 8
        const val GATE = 0.0
        val options =
            QuicOptions(
                applicationProtocols = listOf(ApplicationProtocol("test")),
                peerVerification = PeerVerification.Skipped,
                idleTimeout = IdleTimeout.After(30.seconds),
                pmtuDiscovery = PmtuDiscovery.Off,
                datagrams = DatagramSupport.Enabled(DatagramOptions(sendQueueLen = DEPTH)),
            )
    }
}
