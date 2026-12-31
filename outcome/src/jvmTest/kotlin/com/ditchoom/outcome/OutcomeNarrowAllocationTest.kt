package com.ditchoom.outcome

import com.ditchoom.testshared.AllocationWindows
import kotlin.test.Test
import kotlin.test.assertEquals

/** The second type parameter is erased: an `Outcome<R, F>` made without waiting allocates nothing, a narrow `F` and `Nothing` included. */
class OutcomeNarrowAllocationTest {
    private val value = Any()
    private val failure = DeadlinePassed(0)
    private var sink = 0L

    private fun made(i: Int): Outcome<Any, DeadlinePassed> = if (i % 7 == 0) Outcome.failed(failure) else Outcome.ok(value)

    private fun unwrap(o: Outcome<Any, DeadlinePassed>): Any {
        val v = o.orReturn { return value }
        return v
    }

    private fun round() {
        for (i in 0 until ROUND_CALLS) {
            val o = made(i)
            sink += o.fold({ 1 }, { 2 })
            if (unwrap(o) === value) sink++
            if (o.getOrElse { value } === value) sink++
            val cannotFail: Outcome<Any, Nothing> = Outcome.ok(value)
            if (cannotFail.fold({ 1 }, { it }) == 1) sink++
        }
    }

    @Test
    fun aNarrowFailureTypeAllocatesNothing() {
        repeat(WARM_UP) { round() }
        val id = Thread.currentThread().id
        val perRound =
            AllocationWindows.roundsOn(longArrayOf(id), ROUNDS) { round() }.all(0)
        assertEquals(0L, perRound.min(), "bytes per round of $ROUND_CALLS calls: ${perRound.toList()}")
    }

    private companion object {
        const val WARM_UP = 300
        const val ROUNDS = 8
        const val ROUND_CALLS = 10_000
    }
}
