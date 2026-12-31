package com.ditchoom.websocket.conformance

import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Split
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.Step as KitStep

/** What a row comes to, as Autobahn reports it: OK, NON-STRICT and INFORMATIONAL all pass. */
internal sealed interface Verdict {
    data object Passes : Verdict

    data class Fails(
        val why: Why,
    ) : Verdict
}

/** The kit's id for an Autobahn case: `2.5` is `Autobahn(2, 5, 0)` (a case directly under its section has no third number). */
internal fun AutobahnId.kitId(): CaseId.Autobahn = CaseId.Autobahn(parts[0], parts[1], parts.getOrElse(2) { 0 })

/**
 * The Autobahn rows [rows] as a kit table over [com.ditchoom.websocket.WsCarrier]: every row is run at every split the kit
 * cuts its script at (one read per burst the fuzzingserver writes), or, [framed], with one read per frame and per chop
 * the case writes, and judged by Autobahn's own criteria ([judge]).
 */
internal abstract class AutobahnTable(
    name: String,
    private val rows: List<AutobahnRow>,
    private val framed: Boolean = false,
) : ConformanceTable<Verdict>(if (framed) "$name-framed" else name) {
    private val byId = rows.associateBy { it.id.kitId() }

    // A tiny row still costs a session open (about 135 offered bytes over 10 flushes: 130 to 160 units), and a row of up to
    // 4 MiB 2 to 2.5 units a byte (the round trips 7.5): the kit's default budget is below that, and nothing here rescans.
    override val workBudget get() = WorkBudget(base = 160, perByte = 8)

    override val cases: List<Case<Verdict>> =
        rows.map { Case(it.id.kitId(), scriptOf(it, framed), Verdict.Passes) }

    override fun observe(
        case: Case<Verdict>,
        steps: List<KitStep>,
    ): Verdict {
        val row = byId.getValue(case.id as CaseId.Autobahn)
        return when (val behavior = judge(row, runRow(row, steps))) {
            is Behavior.Failed -> Verdict.Fails(behavior.why)
            Behavior.Ok, Behavior.NonStrict, Behavior.Informational -> Verdict.Passes
        }
    }

    /**
     * Every cut of a burst up to 4 KiB (the kit's own rule stops at 256: the framed twin keeps that, its steps being single frames and chops). Past that a read that ends inside the payload is no
     * different from any other, so the cuts are the ends (the first and last 16 offsets, where the header and the frame's
     * edge are), the middle and the powers of two with their neighbours: about 75 runs of a 64 KiB burst instead of the kit's
     * 260, and no byte-by-byte run (256 KiB is 262 144 reads of one byte).
     */
    override fun splitsOf(case: Case<Verdict>): List<Split> {
        val longest = case.script.longestPeerStep
        // megabytes of payload, or a thousand round trips: a read cut at the first bytes of a header and of a payload, and the whole
        val row = byId.getValue(case.id as CaseId.Autobahn)
        if (row.deflate != null) return listOf(Split.Whole, Split.At(1), Split.At(7))
        if (row.bulk != null || row.steps.size > 100) {
            // from a megabyte up a read cut inside the payload is no different from the whole (about 36 ns a byte on Kotlin/Native, per run)
            val huge = (row.bulk?.length ?: 0) >= 1024 * 1024
            return if (huge) {
                listOf(Split.Whole)
            } else {
                listOf(Split.Whole, Split.At(1), Split.At(3), Split.At(33)) + if (longest > 65537) listOf(Split.At(65537)) else emptyList()
            }
        }
        if (longest <= if (framed) 256 else EXHAUSTIVE) {
            return buildList {
                add(Split.Whole)
                if (longest > 1) add(Split.ByteByByte)
                for (k in 1 until longest) add(Split.At(k))
            }
        }
        val at = HashSet<Int>()
        for (k in 1..EDGE) at += k
        for (k in longest - EDGE until longest) at += k
        for (k in longest / 2 - 1..longest / 2 + 1) at += k
        var p = 32
        while (p < longest) {
            for (k in p - 1..p + 1) if (k in 1 until longest) at += k
            p *= 2
        }
        return listOf<Split>(Split.Whole) + at.sorted().map { Split.At(it) }
    }

    private companion object {
        const val EXHAUSTIVE = 4096
        const val EDGE = 16
    }
}

internal fun sectionRows(section: Int): List<AutobahnRow> = allRows.filter { it.id.parts.first() == section }

/** A table of the given rows, for a test that builds its own. */
internal fun tableOf(
    name: String,
    rows: List<AutobahnRow>,
    framed: Boolean = false,
): AutobahnTable = object : AutobahnTable(name, rows, framed) {}
