package com.ditchoom.sansio.testkit.conformance

import com.ditchoom.sansio.testkit.JupiterTest
import kotlin.test.Test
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

    /**
     * The most [Work] a run (a case at one split) may take, by the bytes of its case. It counts work, not time, so it holds
     * on a slow simulator as on a laptop, and a per-split cost blowup (a quadratic re-parse, work per byte growing with the
     * input) fails it on every platform alike. A table sets it from its own measured maximum, printed with every run, plus
     * a little headroom. The default is for a table with no machine behind it: it opens in 64 units and spends 16 a byte.
     */
    public open val workBudget: WorkBudget get() = WorkBudget(base = DEFAULT_BASE, perByte = DEFAULT_PER_BYTE)

    /**
     * The most buffer capacity a run may hold at once, by the bytes of its case, and it must give everything back by the end.
     * It counts what a [HeldBuffers] made, so a table whose machine takes its buffers from one answers for them; a table that
     * uses none holds nothing and the default (nothing) fits it. A machine that keeps a buffer for each piece it is sent holds
     * more the smaller the pieces: the byte-by-byte run is the one that exceeds this.
     */
    public open val heldBudget: HeldBudget get() = HeldBudget(base = 0, perByte = 0)

    @Test
    @JupiterTest
    public fun everyCaseHoldsAtEverySplit() {
        val started = TimeSource.Monotonic.markNow()
        val failures = ArrayList<String>()
        val seen = HashSet<CaseId>()
        var runs = 0
        var worst = 0.0
        var worstAt = "none"
        var total = 0L
        var mostHeld = 0L
        var mostHeldAt = "none"
        for (case in cases) {
            if (!seen.add(case.id)) failures += "duplicate id ${case.id.source}"
            for (split in splitsOf(case)) {
                runs++
                val ran = run(case, split)
                total += ran.work.total
                val ratio = ran.work.total.toDouble() / workBudget.allowed(peerBytes(case))
                if (ratio > worst) {
                    worst = ratio
                    worstAt = "${case.id.source} at ${split.source}: ${ran.work}"
                }
                if (ran.work.heldPeak > mostHeld) {
                    mostHeld = ran.work.heldPeak
                    mostHeldAt = "${case.id.source} at ${split.source}"
                }
                if (ran is RowRun.Failed) failures += ran.report
            }
        }
        println(
            "conformance $name on ${platformName()}: ${cases.size} cases, $runs runs, $total work units, " +
                "${started.elapsedNow()} (information only); " +
                "worst run uses ${(worst * 100).toInt()}% of its budget ($workBudget) at $worstAt; " +
                "most held $mostHeld bytes of buffer (budget $heldBudget) at $mostHeldAt",
        )
        if (failures.isNotEmpty()) {
            throw AssertionError("conformance $name: ${failures.size} failing\n" + failures.joinToString("\n"))
        }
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
        val work = Work()
        val played = case.script.played(split)
        work.steps = played.size.toLong()
        work.bytesFed = peerBytes(case).toLong()
        val observed =
            try {
                WorkMeter.start(work)
                observe(case, played)
            } catch (thrown: Throwable) {
                return RowRun.Failed(work, "FAILED ${case.id.source} at ${split.source}: threw $thrown\n  ${replayOf(case, split)}")
            } finally {
                WorkMeter.stop()
            }
        val allowed = workBudget.allowed(peerBytes(case))
        if (work.total > allowed) {
            return RowRun.Failed(
                work,
                "FAILED ${case.id.source} at ${split.source}: work $work is over its budget of $allowed units " +
                    "($workBudget for ${peerBytes(case)} peer bytes)\n  ${replayOf(case, split)}",
            )
        }
        val heldAllowed = heldBudget.allowed(peerBytes(case))
        if (work.heldPeak > heldAllowed) {
            return RowRun.Failed(
                work,
                "FAILED ${case.id.source} at ${split.source}: held ${work.heldPeak} bytes of buffer at once, over its budget of " +
                    "$heldAllowed ($heldBudget for ${peerBytes(case)} peer bytes)\n  ${replayOf(case, split)}",
            )
        }
        if (work.heldAtEnd != 0L) {
            return RowRun.Failed(
                work,
                "FAILED ${case.id.source} at ${split.source}: ${work.heldAtEnd} bytes of buffer not given back at the end " +
                    "(peak ${work.heldPeak})\n  ${replayOf(case, split)}",
            )
        }
        if (observed == case.verdict) return RowRun.Held(work)
        return RowRun.Failed(
            work,
            "FAILED ${case.id.source} at ${split.source}:\n  expected ${case.verdict}\n  observed $observed\n  ${replayOf(case, split)}",
        )
    }

    private fun peerBytes(case: Case<V>): Int {
        var n = 0
        for (step in case.script.steps) if (step is Step.Peer) n += step.bytes.remaining()
        return n
    }

    private companion object {
        const val DEFAULT_BASE = 64L
        const val DEFAULT_PER_BYTE = 16L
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

/** How one row ended at one split, and what it cost. */
private sealed interface RowRun {
    val work: Work

    class Held(
        override val work: Work,
    ) : RowRun

    class Failed(
        override val work: Work,
        val report: String,
    ) : RowRun
}
