package com.ditchoom.sansio.testkit

import com.ditchoom.sansio.Observed
import kotlin.test.fail

/**
 * One count held against what the work done allows: [name] was counted [counted] times where [allowed] was the most the work
 * justifies. A count gate is a list of these, each a law of the engine ("one system call per batch", "one wake per pass", "a
 * copy per message at most"), read after a run whose work is known (forced bursts on a virtual link, a fixed number of echoes).
 * Nothing in it is a time: a count is the same on a slow machine and a fast one.
 */
public class CountLaw internal constructor(
    public val name: String,
    public val counted: Long,
    public val allowed: Long,
    private val reading: String,
) {
    /** Null when the count holds; otherwise the sentence that says which count, how many, and the bound it broke. */
    public fun violation(): String? = if (counted > allowed) "$name: counted $counted, at most $allowed allowed ($reading)" else null
}

/** The laws a count gate is made of. */
public object CountLaws {
    /** [counted] is at most [bound] plus [slack] (counting starts and stops while work is in flight; never a time). */
    public fun atMost(
        name: String,
        counted: Long,
        bound: Long,
        slack: Long = 0L,
    ): CountLaw = CountLaw(name, counted, bound + slack, "bound $bound + slack $slack")

    /**
     * [counted] is at most [perUnit] for every [over] units of [units] work: `perUnit(calls, datagrams, 1, 8)` reads "at most one
     * call per eight datagrams" (a batch of eight). Whole numbers only, so there is no rounding to argue with; a partial group
     * rounds up, since work that ends mid-group still made its call.
     */
    public fun perUnit(
        name: String,
        counted: Long,
        units: Long,
        perUnit: Long,
        over: Long = 1L,
        unit: String = "unit",
    ): CountLaw {
        require(over > 0 && perUnit >= 0) { "a rate is perUnit over a positive number of units" }
        val allowed = (units + over - 1) / over * perUnit
        return CountLaw(name, counted, allowed, "$units ${unit}s at $perUnit per $over")
    }
}

/** The sentences of every broken law, then each count in [counts] that no law names: a new count has to say what it is allowed. */
public fun List<CountLaw>.violations(counts: Set<String> = emptySet()): List<String> {
    val known = map { it.name }.toSet()
    return mapNotNull { it.violation() } + (counts - known).sorted().map { "$it: no law, a new count" }
}

/** Fails with every broken law in one message, so a failing gate shows the whole picture and not the first line. */
public fun List<CountLaw>.assertHold(
    headline: String,
    counts: Set<String> = emptySet(),
) {
    val broken = violations(counts)
    if (broken.isNotEmpty()) fail("$headline\n" + broken.joinToString("\n") { "  $it" })
}

/** What this observer saw of fact type [F], summed by [weight] (each fact counts 1 by default; a batch fact weighs its datagrams). */
public inline fun <reified F : Observed> RecordingObserver.counted(weight: (F) -> Long = { 1L }): Long =
    events.filterIsInstance<F>().sumOf(weight)

/**
 * Forces a burst: [units] pieces of work handed over in groups of [burst] at a time, each group in one call of [handOver], so a
 * run's count per unit is the engine's, not the timing of a producer. The last group is the remainder.
 */
public inline fun forcedBursts(
    units: Int,
    burst: Int,
    handOver: (groupSize: Int) -> Unit,
) {
    require(units >= 0 && burst > 0) { "a burst has a positive size" }
    var left = units
    while (left > 0) {
        val group = minOf(burst, left)
        handOver(group)
        left -= group
    }
}
