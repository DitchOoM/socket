package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramQueueLength
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.testing.PerfGates
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.tls.ApplicationProtocol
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
            while (channel.offer(Unit, encoder) === DatagramAnswer.Queued) Unit
            pair.runFor(100.milliseconds)
        }
        val self = Thread.currentThread().id
        val rounds =
            run {
                var sent = 0
                AllocationWindows.roundsOn(
                    longArrayOf(self),
                    ROUNDS,
                    afterEach = {
                        assertEquals(DEPTH, sent, "the queue was empty when the measured sends began")
                        pair.runFor(100.milliseconds)
                    },
                ) {
                    sent = 0
                    while (channel.offer(Unit, encoder) === DatagramAnswer.Queued) sent++
                }
            }
        println("[datagram value send allocation, $name] $DEPTH sends: ${rounds.all(0).joinToString()} B")
        val perSend = rounds.smallest(0).toDouble() / DEPTH
        PerfGates.record(DatagramValueAllocationTests::class.java, name, "caller-bytes", perSend, GATE, "B-per-send")
        assertEquals(0L, rounds.smallest(0), "$DEPTH value sends, rounds ${rounds.all(0).joinToString()} B")
    }

    private companion object {
        const val DEPTH = 64
        const val SMALL = 64
        const val WARM_ROUNDS = 3
        const val ROUNDS = 8
        const val GATE = 0.0
        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withPmtuDiscovery(PmtuDiscovery.Off)
                .withDatagrams(
                    DatagramSupport.Enabled(
                        DatagramOptions.Default.withSendQueueLen((DatagramQueueLength.of(DEPTH) as DatagramQueueLength.Made.Ok).length),
                    ),
                )
    }
}
