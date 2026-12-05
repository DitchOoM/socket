package com.ditchoom.socket.testkit.jit

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * [settledRounds] against code that is still compiling: a method run cold allocates its local object until C2 compiles
 * it and escape analysis removes the object, so a round that overlaps the compile counts the object.
 */
class SettledRoundsTests {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    @Test
    fun aRoundRunWhileItsCodeIsCompilingIsNotCounted() {
        // The witness: the same code measured cold allocates a box per call until C2 has it (HotSpot compiles a method
        // at tier 4 only after thousands of calls), so a round that overlaps the compile counts thousands of boxes.
        val cold = roundOfWitness()
        assertTrue(cold >= MIN_COLD_CALLS * BOX_BYTES, "the cold round allocated $cold B: the witness proves nothing")
        var ran = 0
        val counted =
            settledRounds(1) {
                ran++
                roundOfMeasured()
            }.single()
        assertTrue(ran >= 2, "the first round ran while its code compiled, yet it was counted")
        assertTrue(counted < SETTLED_BYTES, "a round on settled code allocated $counted B for $CALLS calls")
    }

    private fun roundOfWitness(): Long {
        val before = threads.currentThreadAllocatedBytes
        var sum = 0L
        for (i in 0 until CALLS) sum += boxedWitness(i)
        sink = sum
        return threads.currentThreadAllocatedBytes - before
    }

    private fun roundOfMeasured(): Long {
        val before = threads.currentThreadAllocatedBytes
        var sum = 0L
        for (i in 0 until CALLS) sum += boxedMeasured(i)
        sink = sum
        return threads.currentThreadAllocatedBytes - before
    }

    // Two methods, so the witness's compile leaves the measured one cold.
    private fun boxedWitness(i: Int): Long = Box(i).doubled()

    private fun boxedMeasured(i: Int): Long = Box(i).doubled()

    private class Box(
        private val value: Int,
    ) {
        fun doubled(): Long = value * 2L
    }

    private companion object {
        const val CALLS = 200_000
        const val BOX_BYTES = 16L

        /** Below HotSpot's tier-4 invocation threshold (5,000): every one of these calls ran before C2 had the method. */
        const val MIN_COLD_CALLS = 1_000L

        /** Under a box per thousand calls: what is left is the round's own reads of the counter. */
        const val SETTLED_BYTES = CALLS / 1_000 * BOX_BYTES

        @Volatile
        var sink = 0L
    }
}
