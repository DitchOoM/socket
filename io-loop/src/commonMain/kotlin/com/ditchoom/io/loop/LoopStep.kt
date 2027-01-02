package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LoopStepSeen
import com.ditchoom.io.WaitsUntil
import com.ditchoom.io.line
import kotlin.jvm.JvmInline
import kotlin.time.Duration.Companion.nanoseconds

/** The number a loop knows one of its sockets by (its poller's token), or [None] for a step that is about no one socket. */
@JvmInline
@InternalIoApi
value class SeatNumber private constructor(
    private val token: Int,
) {
    /** Calls [at] with the token, or [none]. */
    inline fun <R> fold(
        none: () -> R,
        at: (token: Int) -> R,
    ): R = if (this == None) none() else at(word())

    @PublishedApi
    internal fun word(): Int = token

    override fun toString(): String = fold(none = { "no seat" }, at = { "seat $it" })

    @InternalIoApi
    companion object {
        /** No poller gives this token. */
        val None: SeatNumber = SeatNumber(Int.MIN_VALUE)

        fun of(token: Int): SeatNumber = SeatNumber(token)
    }
}

/** What a loop did, as [LoopRecorder] keeps it. The code is what the entry holds; [of] is the way back. */
@InternalIoApi
sealed class LoopStepKind(
    internal val code: Int,
    internal val label: String,
) {
    override fun toString(): String = label

    /** An entry holds a code that no step has: something else wrote the memory. A report shows it beside the steps that are whole. */
    data object Unreadable : LoopStepKind(StepCode.UNREADABLE, "unreadable")

    data object LoopStarted : LoopStepKind(StepCode.LOOP_STARTED, "loop-started")

    data object LoopStopped : LoopStepKind(StepCode.LOOP_STOPPED, "loop-stopped")

    /** The loop ended with the kernel's refusal: the result is the errno. */
    data object LoopGaveUp : LoopStepKind(StepCode.LOOP_GAVE_UP, "loop-gave-up")

    data object LoopThrew : LoopStepKind(StepCode.LOOP_THREW, "loop-threw")

    /** A turn begins; its deadlines run first. */
    data object TurnBegan : LoopStepKind(StepCode.TURN_BEGAN, "turn-began")

    /** The loop takes what other threads and its own sockets handed it, and runs it: nothing after this step is an item that has not returned. */
    data object WorkTaken : LoopStepKind(StepCode.WORK_TAKEN, "work-taken")

    /** All of it ran: the argument is how many. */
    data object WorkRan : LoopStepKind(StepCode.WORK_RAN, "work-ran")

    /** The loop asks its system to wait: the argument is until when. No answer after it means the system has not returned. */
    data object WaitBegan : LoopStepKind(StepCode.WAIT_BEGAN, "wait-began")

    /** As [WaitBegan], but news came before the sleep: the sockets are looked at without waiting. */
    data object LookBegan : LoopStepKind(StepCode.LOOK_BEGAN, "look-began")

    /** The wait returned: the result is how many sockets it named (io_uring: what it answered), the argument what ended it. */
    data object WaitEnded : LoopStepKind(StepCode.WAIT_ENDED, "wait-ended")

    /** The wait named this seat: the result is what it is ready for. Only a [full recording][LoopRecorder] holds these. */
    data object SeatReady : LoopStepKind(StepCode.SEAT_READY, "seat-ready")

    /** The code of this seat runs from here on: the argument is how many seats wait for their turn behind it. */
    data object SeatServed : LoopStepKind(StepCode.SEAT_SERVED, "seat-served")

    /** Steps of application code that only the loop's thread runs follow. */
    data object HandlersRun : LoopStepKind(StepCode.HANDLERS_RUN, "handlers-run")

    /** The network stack called this seat's link back on a thread of its own, and the loop hears of it now. */
    data object CalledBack : LoopStepKind(StepCode.CALLED_BACK, "called-back")

    /** The loop read its clock: the argument is what it said. Only a [full recording][LoopRecorder] holds these. */
    data object ClockRead : LoopStepKind(StepCode.CLOCK_READ, "clock-read")

    /** The loop's own thread handed the loop work. Only a [full recording][LoopRecorder] holds these. */
    data object OwnWork : LoopStepKind(StepCode.OWN_WORK, "own-work")

    /** io_uring: the queue was taken onto the ring: the argument is how many operations. */
    data object QueueDrained : LoopStepKind(StepCode.QUEUE_DRAINED, "queue-drained")

    /** io_uring: `io_uring_submit` answered: the result is what it answered. */
    data object Submit : LoopStepKind(StepCode.SUBMIT, "submit")

    /** io_uring: the ring was asked for completions it held back. */
    data object Reap : LoopStepKind(StepCode.REAP, "reap")

    /** io_uring: a cancel by a call of its own begins: the argument is the operation's `user_data`. */
    data object CancelBegan : LoopStepKind(StepCode.CANCEL_BEGAN, "cancel-now-began")

    data object CancelEnded : LoopStepKind(StepCode.CANCEL_ENDED, "cancel-now-ended")

    /** io_uring: the loop sleeps after a refusal: the argument is the microseconds. */
    data object Pause : LoopStepKind(StepCode.PAUSE, "pause")

    @InternalIoApi
    companion object {
        /** The kind of [code]. A reader asks only for an entry whose numbers agreed, which no one wrote but this recorder. */
        internal fun of(code: Int): LoopStepKind =
            when (code) {
                StepCode.LOOP_STARTED -> LoopStarted
                StepCode.LOOP_STOPPED -> LoopStopped
                StepCode.LOOP_GAVE_UP -> LoopGaveUp
                StepCode.LOOP_THREW -> LoopThrew
                StepCode.TURN_BEGAN -> TurnBegan
                StepCode.WORK_TAKEN -> WorkTaken
                StepCode.WORK_RAN -> WorkRan
                StepCode.WAIT_BEGAN -> WaitBegan
                StepCode.LOOK_BEGAN -> LookBegan
                StepCode.WAIT_ENDED -> WaitEnded
                StepCode.SEAT_READY -> SeatReady
                StepCode.SEAT_SERVED -> SeatServed
                StepCode.CALLED_BACK -> CalledBack
                StepCode.CLOCK_READ -> ClockRead
                StepCode.HANDLERS_RUN -> HandlersRun
                StepCode.OWN_WORK -> OwnWork
                StepCode.QUEUE_DRAINED -> QueueDrained
                StepCode.SUBMIT -> Submit
                StepCode.REAP -> Reap
                StepCode.CANCEL_BEGAN -> CancelBegan
                StepCode.CANCEL_ENDED -> CancelEnded
                StepCode.PAUSE -> Pause
                else -> Unreadable
            }
    }
}

/** One step a reader copied whole. [number] counts the steps written, from 0. What [result] and [argument] say is [kind]'s. */
@InternalIoApi
class LoopStep internal constructor(
    val number: Long,
    val kind: LoopStepKind,
    val turn: Long,
    val seat: SeatNumber,
    val result: Int,
    val argument: Long,
    /** The loop's clock at the last reading it took before the step: a step may be a little later. */
    val at: Nanos,
) {
    /** The step as a report tells it to an app; [now] is a reading of the loop's clock. */
    internal fun seen(now: Nanos): LoopStepSeen {
        val ago = (now - at).nanoseconds
        return when (kind) {
            LoopStepKind.Unreadable -> LoopStepSeen.Unreadable(number, turn, ago)
            LoopStepKind.LoopStarted -> LoopStepSeen.LoopStarted(number, turn, ago)
            LoopStepKind.LoopStopped -> LoopStepSeen.LoopStopped(number, turn, ago)
            LoopStepKind.LoopGaveUp -> LoopStepSeen.LoopGaveUp(number, turn, ago, result)
            LoopStepKind.LoopThrew -> LoopStepSeen.LoopThrew(number, turn, ago)
            LoopStepKind.TurnBegan -> LoopStepSeen.TurnBegan(number, turn, ago)
            LoopStepKind.WorkTaken -> LoopStepSeen.WorkTaken(number, turn, ago)
            LoopStepKind.WorkRan -> LoopStepSeen.WorkRan(number, turn, ago, argument)
            LoopStepKind.WaitBegan -> LoopStepSeen.WaitBegan(number, turn, ago, until(now))
            LoopStepKind.LookBegan -> LoopStepSeen.LookBegan(number, turn, ago, until(now))
            LoopStepKind.WaitEnded -> LoopStepSeen.WaitEnded(number, turn, ago, result)
            LoopStepKind.SeatReady -> LoopStepSeen.SeatReady(number, turn, ago, seatToken(), result)
            LoopStepKind.SeatServed -> LoopStepSeen.SeatServed(number, turn, ago, seatToken(), result, argument)
            LoopStepKind.HandlersRun -> LoopStepSeen.HandlersRun(number, turn, ago)
            LoopStepKind.CalledBack -> LoopStepSeen.CalledBack(number, turn, ago, seatToken())
            LoopStepKind.ClockRead -> LoopStepSeen.ClockRead(number, turn, ago, argument)
            LoopStepKind.OwnWork -> LoopStepSeen.OwnWork(number, turn, ago)
            LoopStepKind.QueueDrained -> LoopStepSeen.QueueDrained(number, turn, ago, argument)
            LoopStepKind.Submit -> LoopStepSeen.Submit(number, turn, ago, result)
            LoopStepKind.Reap -> LoopStepSeen.Reap(number, turn, ago, result)
            LoopStepKind.CancelBegan -> LoopStepSeen.CancelBegan(number, turn, ago, argument)
            LoopStepKind.CancelEnded -> LoopStepSeen.CancelEnded(number, turn, ago, argument, result)
            LoopStepKind.Pause -> LoopStepSeen.Pause(number, turn, ago, argument)
        }
    }

    private fun until(now: Nanos): WaitsUntil =
        if (argument == Long.MAX_VALUE) WaitsUntil.Woken else WaitsUntil.In((argument - now.value).nanoseconds)

    private fun seatToken(): Int = seat.fold(none = { Int.MIN_VALUE }, at = { it })

    internal fun line(now: Nanos): String = seen(now).line()

    /** What a second run of the same loop on the same answers writes again: everything there is. */
    override fun equals(other: Any?): Boolean =
        other is LoopStep &&
            other.number == number &&
            other.kind === kind &&
            other.turn == turn &&
            other.seat == seat &&
            other.result == result &&
            other.argument == argument &&
            other.at.value == at.value

    override fun hashCode(): Int = 31 * (31 * number.hashCode() + kind.code) + argument.hashCode()

    override fun toString(): String = "#$number turn $turn at ${at.value} ${kind.label} $seat result=$result argument=$argument"
}

/** The kinds as an entry holds them. */
internal object StepCode {
    const val UNREADABLE = 0
    const val LOOP_STARTED = 1
    const val LOOP_STOPPED = 2
    const val LOOP_GAVE_UP = 3
    const val LOOP_THREW = 4
    const val TURN_BEGAN = 5
    const val QUEUE_DRAINED = 6
    const val SUBMIT = 7
    const val WAIT_BEGAN = 8
    const val WAIT_ENDED = 9
    const val REAP = 10
    const val CANCEL_BEGAN = 11
    const val CANCEL_ENDED = 12
    const val PAUSE = 13
    const val WORK_TAKEN = 14
    const val WORK_RAN = 15
    const val LOOK_BEGAN = 16
    const val SEAT_READY = 17
    const val SEAT_SERVED = 18
    const val CALLED_BACK = 19
    const val CLOCK_READ = 20
    const val HANDLERS_RUN = 21
    const val OWN_WORK = 22
}
