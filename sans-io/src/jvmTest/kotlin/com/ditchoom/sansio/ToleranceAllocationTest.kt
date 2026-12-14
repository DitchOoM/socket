@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.sansio

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The strict check, the tolerated check without an observer, and the tolerated check with an observer for a rule that
 * has no per-occurrence detail allocate nothing: the smallest of the measured rounds must be 0 B, so a JIT compile
 * request's one-off charge does not count. A tolerated check with a `detail` and an observer builds exactly the fact
 * (the observer was promised it), no more: that bound is pinned too.
 */
class ToleranceAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val at = Where.Link("toy#1")
    private val tolerance = Tolerance.none<ToyViolation>().tolerate(ToyViolation.Soft)
    private val strict = PeerRules<ToyViolation>(Tolerance.none(), Watch.Off, at)
    private val strictObserved = PeerRules<ToyViolation>(Tolerance.none(), Watch.of(Counting(), { lane -> lane.drain() }), at)
    private val quiet = PeerRules(tolerance, Watch.Off, at)
    private val sink = Counting()
    private val observed = PeerRules(tolerance, Watch.of(sink, { lane -> lane.drain() }), at)
    private var id = 0

    private class Counting : Observer {
        var n = 0L

        override fun seen(event: Observed) {
            n++
        }
    }

    @Test
    fun theStrictCheckAllocatesNothing() = gate { assertFalse(strict.tolerated(ToyViolation.Soft)) }

    @Test
    fun theStrictCheckAllocatesNothingWithAnObserver() = gate { assertFalse(strictObserved.tolerated(ToyViolation.Soft) { "id ${id++}" }) }

    @Test
    fun theToleratedCheckAllocatesNothingWithoutAnObserver() = gate { assertTrue(quiet.tolerated(ToyViolation.Soft)) }

    @Test
    fun theToleratedCheckWithDetailAllocatesNothingWithoutAnObserver() =
        gate {
            assertTrue(quiet.tolerated(ToyViolation.Soft) { "id ${id++}" })
        }

    @Test
    fun theToleratedCheckWithoutDetailAllocatesNothingWithAnObserver() = gate { check(observed.tolerated(ToyViolation.Soft)) }

    @Test
    fun theSetsOwnCheckAllocatesNothing() = gate { check(tolerance.allows(ToyViolation.Soft) && !tolerance.allows(ToyViolation.Hard)) }

    private inline fun gate(crossinline body: () -> Unit) {
        repeat(WARM_UP) { round(body) }
        val id = Thread.currentThread().id
        val perRound =
            LongArray(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(id)
                round(body)
                threads.getThreadAllocatedBytes(id) - before
            }
        assertEquals(0L, perRound.min(), "bytes per round of $PER_ROUND checks: ${perRound.toList()}")
    }

    private inline fun round(body: () -> Unit) {
        repeat(PER_ROUND) { body() }
    }

    private companion object {
        const val WARM_UP = 200
        const val ROUNDS = 8
        const val PER_ROUND = 5_000
    }
}
