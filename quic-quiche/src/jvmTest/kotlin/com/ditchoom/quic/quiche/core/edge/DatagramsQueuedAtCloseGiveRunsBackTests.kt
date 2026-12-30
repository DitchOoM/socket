@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramQueueLength
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Datagrams that sit in a connection's send queue when it closes were copied out of the caller's buffer into pooled runs.
 * The close drops them, and the runs go back to the pool: the pool's out count is what it was before the sends.
 */
class DatagramsQueuedAtCloseGiveRunsBackTests {
    private val options =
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

    /** The runs a pair that queued [queued] datagrams and closed leaves out, over what the pair's own end leaves out. */
    private fun leftOutAfter(
        queued: Int,
        delivered: Boolean = false,
    ): Int {
        val before = PoolRuns.out()
        VirtualPair.with(options) { pair ->
            pair.accept()
            val channel = pair.client.connection.coreDatagrams
            val payload = BufferPool.io.allocate(SMALL.bytes).apply { repeat(SMALL) { writeByte(it.toByte()) } }
            // The loop does not run while the test sends, so nothing drains the queue it fills.
            repeat(queued) {
                payload.resetForRead()
                assertSame(DatagramAnswer.Queued, channel.offer(payload), "send $it")
            }
            payload.freeIfNeeded()
            // The loops run: the datagrams reach the server, whose application never reads them.
            if (delivered) pair.runFor(200.milliseconds)
            pair.client.connection.abandon(QuicError.NoError)
            pair.runFor(500.milliseconds)
        }
        // The loops return what they hold as they stop, on their own threads: wait for it, within a bound.
        val deadline = System.nanoTime() + SETTLE_NANOS
        var last = PoolRuns.out()
        var steadySince = System.nanoTime()
        while (System.nanoTime() < deadline && System.nanoTime() - steadySince < STEADY_NANOS) {
            Thread.onSpinWait()
            val now = PoolRuns.out()
            if (now != last) {
                last = now
                steadySince = System.nanoTime()
            }
        }
        return last - before
    }

    @Test
    fun aFullSendQueueClosedBeforeItDrainsGivesItsRunsBack() {
        leftOutAfter(0) // the first pair of the process starts what the process keeps
        val control = leftOutAfter(0)
        val queued = leftOutAfter(DEPTH)
        assertEquals(control, queued, "the $DEPTH datagrams the close dropped went back to the pool")
    }

    /** Datagrams that arrived at the server's end and were never read are held by its connection until it ends. */
    @Test
    fun datagramsDeliveredAndNeverReadGoBackWhenTheServersConnectionEnds() {
        leftOutAfter(0)
        val control = leftOutAfter(0)
        val delivered = leftOutAfter(DEPTH, delivered = true)
        assertEquals(control, delivered, "the datagrams the server never read went back to the pool")
    }

    private companion object {
        const val DEPTH = 64
        const val SMALL = 64
        const val SETTLE_NANOS = 5_000_000_000L
        const val STEADY_NANOS = 300_000_000L
    }
}
