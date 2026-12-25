package com.ditchoom.io.testkit.wait

import com.ditchoom.io.ExperimentalIoApi
import kotlin.time.Duration

/** What a scenario does with the reader, in order. */
@ExperimentalIoApi
internal sealed interface WaitStep {
    /** A read with [deadline], asked now. */
    class Read(
        val deadline: Duration,
    ) : WaitStep

    /** A read with [deadline] is asked, and its caller leaves at [at]: the next step starts there. */
    class Cancelled(
        val deadline: Duration,
        val at: Duration,
    ) : WaitStep
}

/**
 * What a protocol that does as [rule] says answers each [WaitStep.Read] of [steps] over [script]: the whole of the scenario, computed and
 * not played, so the one definition of the rules is here and not in each protocol.
 *
 * A piece that arrived before a read began is there when it begins, and it counts as arriving at that moment. A read that passed took
 * nothing: what had arrived stays for the next. A read that was answered took everything up to the bytes that completed its answer.
 */
@ExperimentalIoApi
internal fun expectedTrace(
    rule: WaitRule,
    tie: Tie,
    script: PeerScript,
    steps: List<WaitStep>,
): List<Observation> {
    var now = Duration.ZERO
    var left = script.pieces
    val trace = ArrayList<Observation>()
    for (step in steps) {
        when (step) {
            is WaitStep.Cancelled -> now = step.at
            is WaitStep.Read -> {
                var anchor = now
                var result = Observation(Observation.Kind.Passed, anchor + step.deadline)
                var taken = 0
                var settled = false
                for (piece in left) {
                    val due = maxOf(piece.at, now)
                    val limit = anchor + step.deadline
                    val late = due > limit || (due == limit && tie == Tie.DeadlineFirst && due > now)
                    if (late) {
                        result = Observation(Observation.Kind.Passed, limit)
                        settled = true
                        break
                    }
                    taken++
                    if (piece.kind === PieceKind.Last) {
                        result = Observation(Observation.Kind.Answered, due)
                        settled = true
                        break
                    }
                    if (counts(rule, piece.kind)) anchor = due
                }
                if (!settled) result = Observation(Observation.Kind.Passed, anchor + step.deadline)
                if (result.kind == Observation.Kind.Answered) left = left.drop(taken)
                now = result.at
                trace += result
            }
        }
    }
    return trace
}

private fun counts(
    rule: WaitRule,
    kind: PieceKind,
): Boolean =
    when (rule) {
        WaitRule.OneEndInAll -> false
        is WaitRule.SinceProgress ->
            when (kind) {
                PieceKind.Head -> Progress.AnyByte in rule.counts
                PieceKind.Content -> Progress.AnyByte in rule.counts || Progress.Content in rule.counts
                is PieceKind.Nothing -> Progress.AnyByte in rule.counts || Progress.WholePiece in rule.counts
                PieceKind.Last -> true
            }
    }
