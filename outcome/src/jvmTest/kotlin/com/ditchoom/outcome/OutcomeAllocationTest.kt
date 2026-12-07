package com.ditchoom.outcome

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * An outcome whose value was made without waiting allocates nothing: made, folded, `getOrElse` and `orReturn`, and a
 * failure leaf passed through. Each round is measured on its own and the smallest must be 0 B: a per-call allocation
 * shows in every round, a JIT compile request's one-off string resolution in one. Holds with `-XX:TieredStopAtLevel=1` too.
 */
class OutcomeAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val value = Any()
    private val failure: Failure = End.PeerFinished
    private var sink = 0L

    private fun made(i: Int): Outcome<Any> = if (i % 7 == 0) Outcome.failed(failure) else Outcome.ok(value)

    private fun unwrap(o: Outcome<Any>): Any {
        val v = o.orReturn { return value }
        return v
    }

    private fun round() {
        for (i in 0 until ROUND_CALLS) {
            val o = made(i)
            sink += o.fold({ 1 }, { 2 })
            if (unwrap(o) === value) sink++
            if (o.getOrElse { value } === value) sink++
            if (Outcome.Ok.fold({ 1 }, { 2 }) == 1) sink++
        }
    }

    @Test
    fun theSuccessPathAllocatesNothing() {
        repeat(WARM_UP) { round() }
        val id = Thread.currentThread().id
        val perRound =
            LongArray(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(id)
                round()
                threads.getThreadAllocatedBytes(id) - before
            }
        assertEquals(0L, perRound.min(), "bytes per round of $ROUND_CALLS calls: ${perRound.toList()}")
    }

    private companion object {
        const val WARM_UP = 300
        const val ROUNDS = 8
        const val ROUND_CALLS = 10_000
    }
}
