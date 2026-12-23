package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.loop.Loop
import com.ditchoom.testshared.AllocationWindows

/**
 * The loop an allocation gate holds to its limit: the one its connection is on, by that loop's thread. Other client loops live in the same
 * process under the same name prefix (the shared set's, and an earlier test's that is still closing, which no test waits for), and what they
 * allocate is not this connection's. They are read beside it, so a red gate can say what ran then.
 */
internal class GatedLoop(
    private val loop: Loop,
) {
    /** The process's client threads, handler lanes among them, this loop's own first. */
    private val threads =
        Thread
            .getAllStackTraces()
            .keys
            .filter { it.name.startsWith(LOOP_THREAD) }
            .sortedBy { it.name != loop.name }

    init {
        check(threads.count { it.name == loop.name } == 1) { "one thread is ${loop.name}: ${threads.map { it.name }}" }
    }

    /**
     * [rounds] rounds of [round], which does one and answers how many operations it held, with the bytes of this loop, of each thread of
     * [also], and of the process's other client threads.
     */
    inline fun measured(
        also: LongArray,
        rounds: Int,
        round: (Int) -> Long,
    ): LoopRounds {
        val ops = LongArray(rounds)
        val passes = LongArray(rounds + 1)
        var index = 0
        passes[0] = passes()
        val bytes =
            AllocationWindows.roundsOn(idsWith(also), rounds, afterEach = { passes[it + 1] = passes() }) { ops[index] = round(index++) }
        return LoopRounds(bytes, ops, passes, also.size, threads.map { it.name })
    }

    /** Own loop first, then [also], then the others. */
    fun idsWith(also: LongArray): LongArray {
        val ids = threads.map { it.id }.toLongArray()
        return longArrayOf(ids[0]) + also + ids.copyOfRange(1, ids.size)
    }

    /** Read off its thread: a count for the evidence, which may be a pass behind. */
    fun passes(): Long = loop.counts.passes
}

/** What [GatedLoop.measured] read. */
internal class LoopRounds(
    private val bytes: AllocationWindows.Rounds,
    private val ops: LongArray,
    private val passes: LongArray,
    private val also: Int,
    /** The client threads' names, the gate's own loop first. */
    private val names: List<String>,
) {
    /** How many operations each round held. */
    fun operations(): List<Long> = ops.toList()

    /** The gate's own loop: its smallest round, in bytes per operation. */
    fun loop(): Double = smallestPerOp(0..0)

    /** The threads [these] of the ones measured beside the loop, summed: their smallest round, in bytes per operation. */
    fun beside(these: IntRange): Double = smallestPerOp(these.first + 1..these.last + 1)

    /** Every client thread of the process, summed: the smallest round, in bytes per operation. Evidence, never a gate's number. */
    fun everyClientThread(): Double = ops.indices.minOf { r -> names.indices.sumOf { bytes.all(at(it))[r] }.toDouble() / ops[r] }

    private fun smallestPerOp(threads: IntRange): Double = ops.indices.minOf { r -> threads.sumOf { bytes.all(it)[r] }.toDouble() / ops[r] }

    private fun at(name: Int): Int = if (name == 0) 0 else also + name

    /** What a red gate prints: each round's operations and loop passes, and its bytes on each client thread by name (one that ended reads below 0). */
    fun evidence(): String =
        buildString {
            append("\n  operations in each round: ${ops.toList()}")
            append("\n  passes of the gate's loop in each round: ${ops.indices.map { passes[it + 1] - passes[it] }}")
            names.forEachIndexed { i, name ->
                append("\n  bytes in each round on $name${if (i == 0) " (the gate's loop)" else ""}: ${bytes.all(at(i))}")
            }
            for (i in 0 until also) append("\n  bytes in each round on measured thread ${i + 1}: ${bytes.all(i + 1)}")
        }
}
