package com.ditchoom.sansio.testkit.conformance

import com.ditchoom.sansio.testkit.JupiterTest
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** One row: [id] says what it stands for, [script] what happens, [verdict] what the machine must end as. */
public class Case<out V : Any>(
    public val id: CaseId,
    public val script: Script,
    public val verdict: V,
)

/**
 * A table of cases against one machine, the way [com.ditchoom.sansio.testkit.ContractSuite] is a suite of rules. A
 * protocol subclasses it, gives [cases] (data) and [observe] (play steps on a fresh machine, answer its typed verdict),
 * and inherits the one test that runs every row at every split of its bytes and reports **all** failing rows at once,
 * each with a paste-ready [Replay] line.
 *
 * [V] is the protocol's own verdict family (a sealed type with value equality), so a wrong close code, a wrong rule and a
 * wrong place in the spec are all different, readable failures.
 *
 * Rows are not tests of their own: one table is one test entry, which keeps the per-row cost to a machine and a script
 * (the H2 table runs 66 rows at every split in ~50 ms on the JVM).
 */
public abstract class ConformanceTable<V : Any>(
    /** The table's name, which a [Ledger] entry names. */
    public val name: String,
) {
    public abstract val cases: List<Case<V>>

    /**
     * Plays [steps] (the case's script, cut as one [Split]) on a fresh machine and answers how it ended. An exception it
     * throws is a failure of the row, reported with the row.
     */
    public abstract fun observe(
        case: Case<V>,
        steps: List<Step>,
    ): V

    /**
     * The splits [case] runs at: every one of its script by default. A table whose unit is atomic by its protocol's own
     * rules (an HPACK header block reaches its decoder whole, because the frame layer joins CONTINUATION first) says so by
     * narrowing this, rather than paying for cuts no machine could see.
     */
    protected open fun splitsOf(case: Case<V>): List<Split> = case.script.splits()

    /** The seed of any randomness the table draws, 0 for a table with none. Printed in every failure and replay line. */
    public open val seed: Long get() = 0L

    /** What the whole table may take on the JVM; a platform scales it ([budgetScale]). */
    public open val budget: Duration get() = 2.seconds

    @Test
    @JupiterTest
    public fun everyCaseHoldsAtEverySplit() {
        val started = TimeSource.Monotonic.markNow()
        val failures = ArrayList<String>()
        val seen = HashSet<CaseId>()
        var runs = 0
        for (case in cases) {
            if (!seen.add(case.id)) failures += "duplicate id ${case.id.source}"
            for (split in splitsOf(case)) {
                runs++
                val ran = run(case, split)
                if (ran is RowRun.Failed) failures += ran.report
            }
        }
        val took = started.elapsedNow()
        println("conformance $name on ${platformName()}: ${cases.size} cases, $runs runs, $took")
        if (failures.isNotEmpty()) {
            throw AssertionError("conformance $name: ${failures.size} failing\n" + failures.joinToString("\n"))
        }
        val allowed = budget * budgetScale()
        if (took > allowed) throw AssertionError("conformance $name took $took, over its budget $allowed on ${platformName()}")
    }

    /** Runs exactly the row and split [replay] names, as a failure printed it; throws when it does not hold. */
    public fun replay(replay: Replay) {
        val case = cases.firstOrNull { it.id == replay.id } ?: throw AssertionError("no case ${replay.id.source} in $name")
        val ran = run(case, replay.split)
        if (ran is RowRun.Failed) throw AssertionError(ran.report)
    }

    /** [replay] of the row [id] at [split], for a `ReplayOne` test that names the two a failure printed. */
    public fun replay(
        id: CaseId,
        split: Split,
    ): Unit = replay(Replay(id, split, seed, platformName()))

    // Built only for a failure: a passing run builds no replay line.
    private fun replayOf(
        case: Case<V>,
        split: Split,
    ): Replay = Replay(case.id, split, seed, platformName())

    private fun run(
        case: Case<V>,
        split: Split,
    ): RowRun {
        val observed =
            try {
                observe(case, case.script.played(split))
            } catch (thrown: Throwable) {
                return RowRun.Failed("FAILED ${case.id.source} at ${split.source}: threw $thrown\n  ${replayOf(case, split)}")
            }
        if (observed == case.verdict) return RowRun.Held
        return RowRun.Failed(
            "FAILED ${case.id.source} at ${split.source}:\n  expected ${case.verdict}\n  observed $observed\n  ${replayOf(case, split)}",
        )
    }
}

/**
 * The line a failure prints, and a `ReplayOne` test pastes to rerun exactly that row on any platform. System properties
 * do not reach Kotlin/Native and JS test binaries, so a replay is Kotlin, not a Gradle flag.
 */
public class Replay(
    public val id: CaseId,
    public val split: Split,
    public val seed: Long,
    public val platform: String,
) {
    override fun toString(): String = "Replay(${id.source}, ${split.source}, seed = $seed, platform = \"$platform\")"
}

/** How one row ended at one split. */
private sealed interface RowRun {
    object Held : RowRun

    class Failed(
        val report: String,
    ) : RowRun
}
