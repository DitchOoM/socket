package com.ditchoom.io.loop.uring

import com.ditchoom.io.LoopDebt
import com.ditchoom.io.LoopDebts
import com.ditchoom.io.LoopStands
import com.ditchoom.io.StuckLoop
import com.ditchoom.io.TurnPart
import com.ditchoom.io.loop.LastStep
import com.ditchoom.io.loop.LoopStanding
import com.ditchoom.io.loop.LoopStep
import com.ditchoom.io.loop.LoopStepKind
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.WatchedLoop
import com.ditchoom.io.loop.monotonicNanos
import kotlin.time.Duration.Companion.nanoseconds

/** The ring's loop as a thread from outside sees it: what its newest step says, and whether its queue holds something it has not taken. */
internal class WatchedRing(
    private val engine: IoUringEngine,
) : WatchedLoop {
    override fun standing(): LoopStanding =
        when (val newest = engine.recorder.lastStep()) {
            LastStep.Moving -> LoopStanding.Moving
            LastStep.NoneYet -> NOT_RUNNING
            is LastStep.At -> after(newest.step)
        }

    private fun after(last: LoopStep): LoopStanding =
        when (last.kind) {
            LoopStepKind.LoopStopped, LoopStepKind.LoopGaveUp, LoopStepKind.LoopThrew -> NOT_RUNNING
            LoopStepKind.WaitBegan -> waiting(last)
            else -> LoopStanding.Owes(LoopStands.InTurn(last.turn, TurnPart.Between), LoopDebts(LoopDebt.Turn, work()), last.number)
        }

    private fun work(): List<LoopDebt> = if (engine.submissionQueueIsEmpty) emptyList() else listOf(LoopDebt.Work)

    private fun waiting(last: LoopStep): LoopStanding {
        val left = last.argument - monotonicNanos()
        val owed = if (left < 0) listOf(LoopDebt.Deadline((-left).nanoseconds)) + work() else work()
        if (owed.isEmpty()) return LoopStanding.Idle(NextDue.at(last.argument), left)
        return LoopStanding.Owes(LoopStands.InKernel, LoopDebts(owed.first(), owed.drop(1)), last.number)
    }

    override fun report(
        stuck: LoopStanding.Owes,
        still: Long,
        bound: Long,
    ): StuckLoop =
        StuckLoop(
            IO_URING_LOOP,
            engine.recorder.read().thread,
            stuck.stands,
            stuck.owes,
            still.nanoseconds,
            bound.nanoseconds,
            engine.recorder.read().seen(Nanos(monotonicNanos())),
        )

    private companion object {
        const val IO_URING_LOOP = "io_uring-poller"
        val NOT_RUNNING = LoopStanding.Idle(NextDue.None, 0L)
    }
}

/** The loop's last [last] steps as text, for a failure report. */
internal fun IoUringEngine.lastSteps(last: Int = STEPS_IN_A_REPORT): String = recorder.read().text(Nanos(monotonicNanos()), last)

private const val STEPS_IN_A_REPORT = 32
