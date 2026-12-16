@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.sansio

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The strict check, the tolerated check without an observer, and the tolerated check with an observer for a rule that
 * has no per-occurrence detail allocate nothing: the smallest of the measured rounds must be 0 B, so a JIT compile
 * request's one-off charge does not count. A tolerated check with a `detail` and an observer builds exactly the fact
 * (the observer was promised it), no more: that bound is pinned too.
 * Inside a measured round only `check`: kotlin.test's assertTrue and assertFalse allocate 40 B a call unless C2 removes it.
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
    private var sevenDigits = 1234567

    private class Counting : Observer {
        var n = 0L

        override fun seen(event: Observed) {
            n++
        }
    }

    @Test
    fun theStrictCheckAllocatesNothing() = gate { check(!strict.tolerated(ToyViolation.Soft)) }

    @Test
    fun theStrictCheckAllocatesNothingWithAnObserver() =
        gate {
            check(!strictObserved.tolerated(ToyViolation.Soft) { Shown("id ${id++}") })
        }

    @Test
    fun theToleratedCheckAllocatesNothingWithoutAnObserver() = gate { check(quiet.tolerated(ToyViolation.Soft)) }

    @Test
    fun theToleratedCheckWithDetailAllocatesNothingWithoutAnObserver() =
        gate {
            check(quiet.tolerated(ToyViolation.Soft) { Shown("id ${id++}") })
        }

    @Test
    fun theToleratedCheckWithoutDetailAllocatesNothingWithAnObserver() = gate { check(observed.tolerated(ToyViolation.Soft)) }

    /**
     * The fact an observer was promised is the whole cost: the 32 B `PeerRuleTolerated` (header, disclosure, rule, place, detail) and
     * nothing around it. The detail here is a literal, so no string is built; the inline lambdas capture nothing, and no
     * argument is boxed. The exact least of the rounds, not a range.
     */
    @Test
    fun theToleratedCheckWithDetailAllocatesExactlyTheFactWithAnObserver() =
        gate(expectedPerCheck = FACT_BYTES) { check(observed.tolerated(ToyViolation.Soft) { Shown("late duplicate") }) }

    /** What a detail built from the occurrence adds is that string and its bytes, nothing else: here 4 + id digits. */
    @Test
    fun aDetailWithAnIdAddsOnlyItsStringToTheFact() =
        gate(expectedPerCheck = FACT_BYTES + STRING_OBJECT_BYTES + BYTES_OF_TEN_CHARS) {
            check(observed.tolerated(ToyViolation.Soft) { Shown("id $sevenDigits") })
        }

    @Test
    fun theSetsOwnCheckAllocatesNothing() = gate { check(tolerance.allows(ToyViolation.Soft) && !tolerance.allows(ToyViolation.Hard)) }

    private inline fun gate(
        expectedPerCheck: Long = 0L,
        crossinline body: () -> Unit,
    ) {
        repeat(WARM_UP) { round(body) }
        val id = Thread.currentThread().id
        val perRound =
            LongArray(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(id)
                round(body)
                threads.getThreadAllocatedBytes(id) - before
            }
        assertEquals(expectedPerCheck * PER_ROUND, perRound.min(), "bytes per round of $PER_ROUND checks: ${perRound.toList()}")
    }

    private inline fun round(body: () -> Unit) {
        repeat(PER_ROUND) { body() }
    }

    private companion object {
        const val WARM_UP = 200
        const val ROUNDS = 8
        const val PER_ROUND = 5_000

        /** An object of three references: a 12 B header and three 4 B compressed references, 8-aligned. */
        const val FACT_BYTES = 32L

        /** A `String`: header, hash, coder, hash-is-zero flag and the array reference, 8-aligned. */
        const val STRING_OBJECT_BYTES = 24L

        /** A Latin-1 `byte[10]`: a 16 B array header and ten bytes, 8-aligned. */
        const val BYTES_OF_TEN_CHARS = 32L
    }
}
