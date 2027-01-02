package com.ditchoom.io

import com.ditchoom.outcome.Value
import kotlin.time.Duration

/**
 * When a loop that waits asked to be woken: by another thread only, or after [In] a time that may be past by already.
 */
sealed interface WaitsUntil {
    /** Only another thread's wake ends the wait. */
    data object Woken : WaitsUntil

    /** The wait ends [fromNow] after the report was made; negative when that time had passed already. */
    @Value
    class In(
        val fromNow: Duration,
    ) : WaitsUntil
}

/**
 * One of the last steps a loop made, as its recorder's ring holds them: what the loop did, in which turn, and how long before the
 * report was made. An app that reads a [StuckLoop] takes the steps with `when`:
 *
 * ```kotlin skip="the log is the app's own"
 * for (step in stuck.report.steps) {
 *     when (step) {
 *         is LoopStepSeen.SeatServed -> log.warn("seat ${step.seat} was served ${step.ago} ago, ${step.waiting} wait behind it")
 *         is LoopStepSeen.WaitBegan -> log.warn("the loop asked the system to wait ${step.ago} ago")
 *         else -> {}
 *     }
 * }
 * ```
 */
sealed interface LoopStepSeen {
    /** Steps written by the loop before this one; the first step a loop made is 0. */
    val number: Long

    /** The loop's turn the step belongs to. */
    val turn: Long

    /** How long before the report was made the step was, on the loop's own clock: within a little of it, the clock is read once a turn. */
    val ago: Duration

    /** Something else wrote the ring's entry: it holds a step that no one made. */
    @Value
    class Unreadable(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
    ) : LoopStepSeen

    /** The loop's thread began to run the loop. */
    @Value
    class LoopStarted(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
    ) : LoopStepSeen

    /** The loop ended in an orderly way. */
    @Value
    class LoopStopped(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
    ) : LoopStepSeen

    /** The loop ended with the kernel's refusal, the operating system's error number [errno]. */
    @Value
    class LoopGaveUp(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
        val errno: Int,
    ) : LoopStepSeen

    /** The loop ended because its own machinery threw. */
    @Value
    class LoopThrew(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
    ) : LoopStepSeen

    /** A turn began; its deadlines run first. */
    @Value
    class TurnBegan(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
    ) : LoopStepSeen

    /** The loop took what other threads and its own sockets handed it, and runs it. */
    @Value
    class WorkTaken(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
    ) : LoopStepSeen

    /** [items] items of work ran to their end. */
    @Value
    class WorkRan(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
        val items: Long,
    ) : LoopStepSeen

    /** The loop asked its system to wait until [until]. No step after it means the system has not returned. */
    @Value
    class WaitBegan(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
        val until: WaitsUntil,
    ) : LoopStepSeen

    /** As [WaitBegan], but news came before the sleep: the sockets are looked at without waiting. */
    @Value
    class LookBegan(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
        val until: WaitsUntil,
    ) : LoopStepSeen

    /** The wait returned, and the system's [answer] is how many sockets it named. */
    @Value
    class WaitEnded(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
        val answer: Int,
    ) : LoopStepSeen

    /** The wait named [seat]: it is ready for [ops]. Only a full recording holds these. */
    @Value
    class SeatReady(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
        val seat: Int,
        val ops: Int,
    ) : LoopStepSeen

    /** The code of [seat] runs from here on, with [ops] to do, and [waiting] seats wait for their turn behind it. */
    @Value
    class SeatServed(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
        val seat: Int,
        val ops: Int,
        val waiting: Long,
    ) : LoopStepSeen

    /** Steps of application code that only the loop's thread runs follow. */
    @Value
    class HandlersRun(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
    ) : LoopStepSeen

    /** The network stack called [seat]'s link back on a thread of its own, and the loop hears of it now. */
    @Value
    class CalledBack(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
        val seat: Int,
    ) : LoopStepSeen

    /** The loop read its clock, which said [reading] nanoseconds. Only a full recording holds these. */
    @Value
    class ClockRead(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
        val reading: Long,
    ) : LoopStepSeen

    /** The loop's own thread handed the loop work. Only a full recording holds these. */
    @Value
    class OwnWork(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
    ) : LoopStepSeen

    /** io_uring: [operations] queued operations were taken onto the ring. */
    @Value
    class QueueDrained(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
        val operations: Long,
    ) : LoopStepSeen

    /** io_uring: `io_uring_submit` answered [answer]. */
    @Value
    class Submit(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
        val answer: Int,
    ) : LoopStepSeen

    /** io_uring: the ring was asked for completions it held back, and answered [answer]. */
    @Value
    class Reap(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
        val answer: Int,
    ) : LoopStepSeen

    /** io_uring: a cancel by a call of its own began, for the operation whose `user_data` is [userData]. */
    @Value
    class CancelBegan(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
        val userData: Long,
    ) : LoopStepSeen

    /** io_uring: the cancel of [userData] ended with the ring's [answer]. */
    @Value
    class CancelEnded(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
        val userData: Long,
        val answer: Int,
    ) : LoopStepSeen

    /** io_uring: the loop slept [micros] microseconds after a refusal. */
    @Value
    class Pause(
        override val number: Long,
        override val turn: Long,
        override val ago: Duration,
        val micros: Long,
    ) : LoopStepSeen
}

/** The line a report prints for [this]: its number, turn, age and what it did. */
@InternalIoApi
fun LoopStepSeen.line(): String {
    val (label, detail) =
        when (this) {
            is LoopStepSeen.Unreadable -> "unreadable" to ""
            is LoopStepSeen.LoopStarted -> "loop-started" to ""
            is LoopStepSeen.LoopStopped -> "loop-stopped" to ""
            is LoopStepSeen.LoopGaveUp -> "loop-gave-up" to " errno=$errno"
            is LoopStepSeen.LoopThrew -> "loop-threw" to ""
            is LoopStepSeen.TurnBegan -> "turn-began" to ""
            is LoopStepSeen.WorkTaken -> "work-taken" to ""
            is LoopStepSeen.WorkRan -> "work-ran" to " items=$items"
            is LoopStepSeen.WaitBegan -> "wait-began" to until.untilText()
            is LoopStepSeen.LookBegan -> "look-began" to until.untilText()
            is LoopStepSeen.WaitEnded -> "wait-ended" to " answer=$answer"
            is LoopStepSeen.SeatReady -> "seat-ready" to " seat $seat ops=$ops"
            is LoopStepSeen.SeatServed -> "seat-served" to " seat $seat ops=$ops waiting=$waiting"
            is LoopStepSeen.HandlersRun -> "handlers-run" to ""
            is LoopStepSeen.CalledBack -> "called-back" to " seat $seat"
            is LoopStepSeen.ClockRead -> "clock-read" to " $reading"
            is LoopStepSeen.OwnWork -> "own-work" to ""
            is LoopStepSeen.QueueDrained -> "queue-drained" to " operations=$operations"
            is LoopStepSeen.Submit -> "submit" to " answer=$answer"
            is LoopStepSeen.Reap -> "reap" to " answer=$answer"
            is LoopStepSeen.CancelBegan -> "cancel-now-began" to " user_data=$userData"
            is LoopStepSeen.CancelEnded -> "cancel-now-ended" to " user_data=$userData answer=$answer"
            is LoopStepSeen.Pause -> "pause" to " micros=$micros"
        }
    return "#$number turn $turn ${ago.inWholeMicroseconds}us ago $label$detail"
}

private fun WaitsUntil.untilText(): String =
    when (this) {
        WaitsUntil.Woken -> " until=woken"
        is WaitsUntil.In -> " until=${fromNow.inWholeMicroseconds}us from now"
    }
