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
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What the facts cost a connection nobody observes, and one whose observer takes only the levels above the fact: nothing. Each
 * place that could tell reads one flag; no fact, no lambda, no label is made, so a datagram, a stream operation or a drop
 * allocates what it did before the facts were there. Named `*AllocationTests`: `coreAllocationTest` runs it.
 */
class QuicFactsOffAllocationTests {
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

    /** The bytes the smallest of several windows of each hook's calls allocated, by name, for those that allocated any. */
    private fun allocating(
        facts: ConnFacts,
        server: ServerCounts,
    ): Map<String, Long> {
        val counts = ConnCounts(facts)
        return hooks(facts, counts, server)
            .mapValues { (_, hook) ->
                repeat(WARM) { hook() }
                AllocationWindows.smallestOf { repeat(ROUNDS) { hook() } }
            }.filterValues { it > 0L }
    }

    @Test
    fun withNothingObservingTheFactsAllocateNothing() {
        val over = allocating(ConnFacts.Off, ServerCounts())
        assertTrue(over.isEmpty(), "bytes allocated by ${AllocationWindows.WINDOWS}-window smallest, per hook, off: $over")
    }

    @Test
    fun withAnObserverTakingOnlyProblemsTheDebugAndInfoFactsAllocateNothing() {
        val watch = TransportConfig.Default.observe(AllLayers.Problem, Observer { }).watch
        val facts = ConnFacts.of(watch, Where.Link("quic#1"), PassCounter())
        val server = ServerCounts(ServerFacts.of(watch, Where.Server(1), PassCounter()))
        val counts = ConnCounts(facts)
        // Only the hooks whose facts are all below Problem: a Warning or Problem fact is built, so it is rightly not here.
        val below =
            mapOf<String, () -> Unit>(
                "received" to { facts.received(0L, 1200, true) },
                "delivered" to { facts.delivered(0L, 1200, true) },
                "written" to { facts.written(0L, 1200, 1200, true) },
                "lossesSeen" to { facts.lossesSeen(0L, 0L) },
                "lateDatagram" to { counts.lateDatagram() },
                "retrySent" to { server.retrySent(peer) },
            )
        val over =
            below
                .mapValues { (_, hook) ->
                    repeat(WARM) { hook() }
                    AllocationWindows.smallestOf { repeat(ROUNDS) { hook() } }
                }.filterValues { it > 0L }
        assertTrue(over.isEmpty(), "bytes of the hooks that allocate under a watch taking only problems: $over")
    }

    private companion object {
        const val WARM = 200_000
        const val ROUNDS = 100_000
    }
}
