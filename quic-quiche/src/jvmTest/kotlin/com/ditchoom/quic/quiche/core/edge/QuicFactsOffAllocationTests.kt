@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.AbortKind
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.Doer
import com.ditchoom.quic.DropReason
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.observe.ConnFacts
import com.ditchoom.quic.quiche.core.observe.ServerCounts
import com.ditchoom.quic.quiche.core.observe.ServerFacts
import com.ditchoom.quic.quiche.core.observe.aborted
import com.ditchoom.quic.quiche.core.observe.delivered
import com.ditchoom.quic.quiche.core.observe.received
import com.ditchoom.quic.quiche.core.observe.written
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.PassCounter
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What the facts cost a connection nobody observes, and one whose observer takes only the levels above the fact: nothing. Each
 * place that could tell reads one flag; no fact, no lambda, no label is made, so a datagram, a stream operation or a drop
 * allocates what it did before the facts were there. Named `*AllocationTests`: `coreAllocationTest` runs it.
 */
class QuicFactsOffAllocationTests {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val peer = PathKey(4, 4433, 0L, 0x7f000001L)

    /** Every place the core tells from, by name, against [facts] and [counts]. */
    private fun hooks(
        facts: ConnFacts,
        counts: ConnCounts,
        server: ServerCounts,
    ): Map<String, () -> Unit> =
        linkedMapOf(
            "received" to { facts.received(0L, 1200, true) },
            "delivered" to { facts.delivered(0L, 1200, true) },
            "written" to { facts.written(0L, 1200, 1200, true) },
            "aborted" to { facts.aborted(0L, AbortKind.Stop, Doer.Us, QuicAppErrorCode(9), AbortWhy.AppAsked) },
            "lossesSeen" to { facts.lossesSeen(1L, 1L) },
            "datagramDropped" to { counts.datagramDropped(DropReason.NoSocketForPath) },
            "datagramExpiredIncoming" to { counts.datagramExpiredIncoming() },
            "datagramEvicted" to { counts.datagramEvicted() },
            "lateDatagram" to { counts.lateDatagram() },
            "unknownDropped" to { server.unknownDropped() },
            "runtDropped" to { server.runtDropped() },
            "quicheRefused" to { server.quicheRefused(peer) },
            "retrySent" to { server.retrySent(peer) },
        )

    /** The bytes each hook allocates per call, by name, those over the tolerance only. */
    private fun allocating(
        facts: ConnFacts,
        server: ServerCounts,
    ): Map<String, Double> {
        val counts = ConnCounts(facts)
        val id = Thread.currentThread().id
        return hooks(facts, counts, server)
            .mapValues { (_, hook) ->
                repeat(WARM) { hook() }
                val before = threads.getThreadAllocatedBytes(id)
                repeat(ROUNDS) { hook() }
                (threads.getThreadAllocatedBytes(id) - before).toDouble() / ROUNDS
            }.filterValues { it >= TOLERANCE }
    }

    @Test
    fun withNothingObservingTheFactsAllocateNothing() {
        val over = allocating(ConnFacts.Off, ServerCounts())
        assertTrue(over.isEmpty(), "bytes per call of the hooks that allocate, off: $over")
    }

    @Test
    fun withAnObserverTakingOnlyWarningsTheDebugAndInfoFactsAllocateNothing() {
        val watch = TransportConfig.Default.observe(AllLayers.Problem, Observer { }).watch
        val facts = ConnFacts.of(watch, Where.Link("quic#1"), PassCounter())
        val server = ServerCounts(ServerFacts.of(watch, Where.Server(1), PassCounter()))
        // Debug and Info hooks only: the drops tell at Debug and Warning, which this watch may take, so the round omits them.
        val counts = ConnCounts(facts)
        repeat(WARM) { facts.received(0L, 1200, true) }
        val id = Thread.currentThread().id
        val before = threads.getThreadAllocatedBytes(id)
        repeat(ROUNDS) {
            facts.received(0L, 1200, true)
            facts.delivered(0L, 1200, true)
            facts.written(0L, 1200, 1200, true)
            facts.lossesSeen(0L, 0L)
            counts.lateDatagram()
            server.retrySent(peer)
        }
        val perRound = (threads.getThreadAllocatedBytes(id) - before).toDouble() / ROUNDS
        assertTrue(perRound < TOLERANCE, "$perRound B per round, a watch taking only problems")
    }

    private companion object {
        const val WARM = 200_000
        const val ROUNDS = 1_000_000

        /** A fraction of a byte per round: the JIT's own compile requests charge a few hundred bytes to the thread over a million rounds. */
        const val TOLERANCE = 0.01
    }
}
