package com.ditchoom.io.loop.testkit.script

import com.ditchoom.io.loop.LoopRecorder
import com.ditchoom.io.loop.LoopStep
import com.ditchoom.io.loop.LoopStepKind
import com.ditchoom.io.loop.LoopSteps
import com.ditchoom.io.loop.LoopTime
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.outcome.Value

/** The recording does not hold all its loop did: it was made by a recorder that keeps the last steps only, or it ran over. */
class PartOfARecording(
    val kept: Int,
    val written: Long,
) : IllegalArgumentException("$kept steps of $written")

/** Thrown out of a wait that the recording has no end of: how a loop that plays is ended. */
class PlaybackOver : RuntimeException("the recording is over")

/** The loop that plays asks for something else than the recorded one did: it reads its clock, or waits, where step [recorded] was made. */
class PlaybackLeftTheRecording(
    val recorded: LoopStep,
) : RuntimeException("the recording goes on with $recorded")

/** What a played run came to. */
sealed interface Played {
    /** Every step is the recorded one: [steps] of them. */
    @Value
    class Same(
        val steps: Int,
    ) : Played

    /** The first step that is another. */
    @Value
    class Differs(
        val recorded: LoopStep,
        val played: LoopStep,
    ) : Played {
        override fun toString(): String = "recorded $recorded, played $played"
    }

    /** The loop that played ended [at] this step of the recording, which it did not make. */
    @Value
    class EndedEarly(
        val at: LoopStep,
    ) : Played {
        override fun toString(): String = "ended before $at"
    }
}

/**
 * Plays what a loop did ([LoopRecorder.whole]) to the production loop again: this is the loop's poller and its clock. Each wait ends as it
 * ended, naming the seats it named; each reading of the clock says what it said; and what other threads handed over ([handedOver], in their
 * order) is handed over again where the recorded loop found it, asleep or on its way there. No time goes by, no socket is asked, and there is
 * one thread: the same run as often as it is wanted.
 *
 * What the loop's seats do is the test's to do again: a recording holds what the system answered, not what the sockets carried. Work the loop
 * hands to itself is a step of its own, and not handed over here.
 *
 * Not played: a deadline armed or a poke made by another thread without work (the recording does not hold whose they were): the loop then
 * waits where it only looked, which [played] tells.
 */
class LoopPlayback(
    recording: LoopSteps,
    handedOver: List<() -> Unit> = emptyList(),
) : Poller,
    LoopTime {
    private val steps = recording.steps
    private val outside = ArrayDeque(handedOver)

    init {
        if (!recording.isEverything) throw PartOfARecording(steps.size, recording.written)
    }

    /** What the loop that plays writes its own steps to. */
    val recorder: LoopRecorder = LoopRecorder.whole()

    /** The clock of the loop that plays: what it reads is a step of its own, as it was of the recorded one's. */
    val time: LoopTime = recorder.noting(this)

    private fun next(): LoopStep = steps.getOrNull(recorder.made.toInt()) ?: throw PlaybackOver()

    override fun now(): Nanos {
        val recorded = next()
        if (recorded.kind === LoopStepKind.LoopStarted) {
            // What was there before the loop's thread was.
            handOver(0)
            return recorded.at
        }
        if (recorded.kind !== LoopStepKind.ClockRead) throw PlaybackLeftTheRecording(recorded)
        val following = steps.getOrNull(recorded.number.toInt() + 1)
        // The recorded loop found news as it was about to sleep: it is there from now on.
        if (following != null && following.kind === LoopStepKind.LookBegan) handOver(recorded.number.toInt() + 1)
        return Nanos(recorded.argument)
    }

    /** How the wait that the loop is in now ended, with [named] told each seat and what it was ready for. */
    fun wait(named: (token: Int, ops: Int) -> Unit): WakeCause {
        val began = recorder.made.toInt() - 1
        val asked = steps.getOrNull(began) ?: throw PlaybackOver()
        if (asked.kind !== LoopStepKind.WaitBegan && asked.kind !== LoopStepKind.LookBegan) throw PlaybackLeftTheRecording(asked)
        var at = began + 1
        while (at < steps.size && steps[at].kind !== LoopStepKind.WaitEnded) at++
        if (at == steps.size) throw PlaybackOver()
        val ended = steps[at]
        for (i in 1..ended.result) steps[at + i].let { seat -> seat.seat.fold(none = { }, at = { named(it, seat.result) }) }
        handOver(at)
        return WakeCause.entries[ended.argument.toInt()]
    }

    /** Hands over what the turn after step [from] took and other threads had handed the loop. */
    private fun handOver(from: Int) {
        val turnEnds = { kind: LoopStepKind -> kind === LoopStepKind.WaitBegan || kind === LoopStepKind.LookBegan }
        val ran =
            (from + 1 until steps.size).asSequence().map { steps[it] }.takeWhile { !turnEnds(it.kind) }.firstOrNull {
                it.kind === LoopStepKind.WorkRan
            } ?: return
        val taken = (ran.number.toInt() downTo 0).first { steps[it].kind === LoopStepKind.WorkTaken }
        val takenBefore = (taken - 1 downTo 0).firstOrNull { steps[it].kind === LoopStepKind.WorkTaken } ?: 0
        val own = (takenBefore until taken).count { steps[it].kind === LoopStepKind.OwnWork }
        recorder.asAnother { repeat((ran.argument - own).toInt()) { outside.removeFirstOrNull()?.invoke() } }
    }

    /** What the run came to, after it. */
    fun played(): Played {
        val mine = recorder.read().steps
        for (i in steps.indices) {
            val recorded = steps[i]
            val played = mine.getOrNull(i) ?: return Played.EndedEarly(recorded)
            if (played != recorded) return Played.Differs(recorded, played)
        }
        return Played.Same(steps.size)
    }

    // ── the poller ──

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause {
        ready.clear()
        return wait(ready::add)
    }

    override fun add(
        socket: SocketRef,
        token: Int,
    ): PollerAnswer = PollerAnswer.Taken

    override fun remove(token: Int) = Unit

    override fun interest(
        token: Int,
        write: WriteInterest,
    ): PollerAnswer = PollerAnswer.Taken

    override fun wake() = Unit

    override fun close() = Unit
}
