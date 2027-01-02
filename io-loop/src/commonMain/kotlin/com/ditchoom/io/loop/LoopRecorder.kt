package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LoopStepSeen
import kotlin.concurrent.atomics.AtomicLong

/** What a reader copied out of a [LoopRecorder]: the whole steps, oldest first. */
@InternalIoApi
class LoopSteps internal constructor(
    val steps: List<LoopStep>,
    /** Entries that changed while they were copied: they are not shown. */
    val torn: Int,
    /** The number of the loop's thread ([currentThreadNumber]); 0 before it started. */
    val thread: Long,
) {
    /** How many steps were written in all, those the ring has let go of included. */
    val written: Long get() = if (steps.isEmpty()) 0L else steps.last().number + 1

    /** The steps are all that the loop ever did: none was let go of, none was torn. */
    val isEverything: Boolean get() = torn == 0 && steps.size.toLong() == written

    /** The last [last] steps as lines for a report, the newest last, with how long before [now] each was. Failure path only. */
    fun text(
        now: Nanos,
        last: Int = SHOWN,
    ): String {
        val shown = steps.takeLast(last)
        return buildString {
            append("  loop steps (thread $thread, the last ${shown.size} of ${steps.size} kept, $written written")
            if (torn > 0) append(", $torn changed while they were read and are not shown")
            append("):")
            for (step in shown) append("\n    ").append(step.line(now))
        }
    }

    /** The last [last] steps as a report tells them to an app, the newest last, each with how long before [now] it was. */
    fun seen(
        now: Nanos,
        last: Int = SHOWN,
    ): List<LoopStepSeen> = steps.takeLast(last).map { it.seen(now) }

    private companion object {
        const val SHOWN = 32
    }
}

/** Where a loop stands, as [LoopRecorder.lastStep] found it. */
@InternalIoApi
sealed interface LastStep {
    /** It has made none. */
    data object NoneYet : LastStep

    /** It made steps while it was looked at. */
    data object Moving : LastStep

    class At(
        val step: LoopStep,
    ) : LastStep
}

/**
 * The last steps of one loop, in a ring of memory that holds numbers and nothing else: a step costs a few stores, no lock and no allocation,
 * and no text is made until a report asks ([LoopSteps.text]). It is what a hang leaves: a loop that sleeps for ever in the kernel, one that
 * spins, or one that a callback holds, each looks different in its last steps.
 *
 * ONE thread writes: the loop's. Entry `n mod room` holds step `n`, in the order [StepStore] says, so a reader on any thread tells an entry
 * that changed while it was copied and never shows it as true.
 *
 * No clock is read for it: a step carries the last reading the loop made ([turnBegan], [waitEnded]).
 *
 * [whole] makes one with room for everything a test's loop does, which also keeps the loop's clock readings and
 * the work it handed itself: that can be played back.
 */
@InternalIoApi
class LoopRecorder private constructor(
    private val room: Int,
    internal val keeps: Keeps,
) {
    /** The process's recorders: the last [LAST] steps. */
    constructor() : this(LAST, Keeps.TheLast)

    internal enum class Keeps { TheLast, Everything }

    /** The ring's memory; a test marks an entry as being written through it. */
    internal val store = StepStore(room)
    private val mask = room - 1L
    private val thread = AtomicLong(0L)

    // Written by the loop's thread only.
    private var next = 0L
    private var turn = 0L
    private var stamp = 0L

    // ── the loop's thread ──

    /** The loop's thread runs, and is the writer from here on. */
    fun loopStarted(at: Nanos) {
        thread.store(currentThreadNumber())
        stamp = at.value
        put(StepCode.LOOP_STARTED)
    }

    fun loopStopped() = put(StepCode.LOOP_STOPPED)

    internal fun loopGaveUp(errno: Int) = put(StepCode.LOOP_GAVE_UP, result = errno)

    fun loopThrew() = put(StepCode.LOOP_THREW)

    internal fun turnBegan(
        turnNumber: Long,
        at: Nanos,
    ) {
        turn = turnNumber
        stamp = at.value
        put(StepCode.TURN_BEGAN)
    }

    internal fun workTaken() = put(StepCode.WORK_TAKEN)

    internal fun workRan(items: Int) = put(StepCode.WORK_RAN, argument = items.toLong())

    /** The loop waits, or only looks, until [due]. */
    internal fun waitBegan(
        plan: SleepPlan,
        due: NextDue,
    ) = put(
        when (plan) {
            SleepPlan.Await -> StepCode.WAIT_BEGAN
            SleepPlan.Skip -> StepCode.LOOK_BEGAN
        },
        argument = due.dueNanos(),
    )

    /** The wait ended with [cause] and named the seats in [ready]: how many, and each of them in a [whole] recording. The last steps name a seat as it is served. */
    internal fun waitEnded(
        ready: ReadyTokens,
        cause: WakeCause,
        at: Nanos,
    ) {
        stamp = at.value
        put(StepCode.WAIT_ENDED, result = ready.count, argument = cause.ordinal.toLong())
        if (keeps === Keeps.Everything) for (i in 0 until ready.count) put(StepCode.SEAT_READY, ready.tokenAt(i), ready.opsAt(i))
    }

    internal fun seatServed(
        seat: SeatNumber,
        ops: Int,
        waiting: Int,
    ) = put(StepCode.SEAT_SERVED, seat.word(), ops, waiting.toLong())

    internal fun handlersRun() = put(StepCode.HANDLERS_RUN)

    internal fun calledBack(token: Int) = put(StepCode.CALLED_BACK, token)

    /** The loop's own thread read [reading] from its clock. Kept by a whole recording only, where the reading is what a playback gives again. */
    fun clockRead(reading: Nanos) = put(StepCode.CLOCK_READ, argument = reading.value)

    /** Any thread: work was handed to the loop. A step of a [whole] recording if the loop's own thread did it: a playback's loop does it again. */
    internal fun handedOver() {
        if (keeps === Keeps.Everything && currentThreadNumber() == thread.load()) put(StepCode.OWN_WORK)
    }

    /** What [hands] does on the loop's thread is another thread's: for a playback, which has one thread. */
    fun asAnother(hands: () -> Unit) {
        val loops = thread.exchange(0L)
        hands()
        thread.store(loops)
    }

    /** How many steps were made. */
    val made: Long get() = next

    /**
     * [time] as the loop of a [whole] recording reads it: each reading the loop's own thread makes from its start on is a step. Other
     * threads read it too, and theirs are none: nobody but the loop's thread writes.
     */
    fun noting(time: LoopTime): LoopTime =
        when (keeps) {
            Keeps.TheLast -> time
            Keeps.Everything -> LoopTime { time.now().also { if (currentThreadNumber() == thread.load()) clockRead(it) } }
        }

    // io_uring's own.

    internal fun drained(count: Int) = put(StepCode.QUEUE_DRAINED, argument = count.toLong())

    internal fun submitted(result: Int) = put(StepCode.SUBMIT, result = result)

    /** The ring's loop asks the kernel to wait for [asked] nanoseconds. */
    internal fun ringWaitBegan(asked: Long) = put(StepCode.WAIT_BEGAN, argument = stamp + asked)

    internal fun ringWaitEnded(
        result: Int,
        at: Nanos,
    ) {
        stamp = at.value
        put(StepCode.WAIT_ENDED, result = result)
    }

    internal fun reaped(result: Int) = put(StepCode.REAP, result = result)

    internal fun cancelBegan(userData: Long) = put(StepCode.CANCEL_BEGAN, argument = userData)

    internal fun cancelEnded(
        userData: Long,
        result: Int,
    ) = put(StepCode.CANCEL_ENDED, result = result, argument = userData)

    internal fun paused(micros: Int) = put(StepCode.PAUSE, argument = micros.toLong())

    private fun put(
        code: Int,
        seat: Int = NO_SEAT,
        result: Int = 0,
        argument: Long = 0L,
    ) {
        val number = next++
        store.write(
            (number and mask).toInt(),
            number + 1,
            (turn shl KIND_BITS) or code.toLong(),
            (seat.toLong() shl Int.SIZE_BITS) or (result.toLong() and RESULT_MASK),
            argument,
            stamp,
        )
    }

    // ── any thread ──

    /**
     * Copies the entries from the thread that calls. [afterEachCopy] runs between an entry's copy and the check of its number, for the test
     * that forces a writer in there; it does nothing otherwise.
     */
    fun read(afterEachCopy: (slot: Int) -> Unit = {}): LoopSteps {
        val steps = ArrayList<LoopStep>()
        var torn = 0
        val out = LongArray(STEP_WORDS - 1)
        for (slot in 0 until room) {
            val first = store.copy(slot, out)
            afterEachCopy(slot)
            val after = store.numberAfter(slot)
            if (first == NEVER_WRITTEN && after == NEVER_WRITTEN) continue
            if (first <= NEVER_WRITTEN || after != first) torn++ else steps += step(first, out)
        }
        steps.sortBy { it.number }
        return LoopSteps(steps, torn, thread.load())
    }

    /** The newest step, or that the loop made more while this looked. */
    fun lastStep(): LastStep {
        var newest = NEVER_WRITTEN
        for (slot in 0 until room) newest = maxOf(newest, store.numberAfter(slot))
        if (newest == NEVER_WRITTEN) return if (store.numberAfter(0) == NEVER_WRITTEN) LastStep.NoneYet else LastStep.Moving
        val slot = ((newest - 1) and mask).toInt()
        val out = LongArray(STEP_WORDS - 1)
        val first = store.copy(slot, out)
        val following = (newest and mask).toInt()
        if (first != newest ||
            store.numberAfter(slot) != newest ||
            store.numberAfter(following).let { it == BEING_WRITTEN || it > newest }
        ) {
            return LastStep.Moving
        }
        return LastStep.At(step(first, out))
    }

    private fun step(
        number: Long,
        words: LongArray,
    ): LoopStep {
        val seat = (words[1] shr Int.SIZE_BITS).toInt()
        return LoopStep(
            number = number - 1,
            kind = LoopStepKind.of((words[0] and KIND_MASK).toInt()),
            turn = words[0] ushr KIND_BITS,
            seat = SeatNumber.of(seat),
            result = words[1].toInt(),
            argument = words[2],
            at = Nanos(words[3]),
        )
    }

    @InternalIoApi
    companion object {
        /** How many steps a loop's ring keeps: a power of two. */
        const val LAST = 512
        private const val KIND_BITS = 8
        private const val KIND_MASK = (1L shl KIND_BITS) - 1
        private const val RESULT_MASK = 0xFFFF_FFFFL
        private const val NEVER_WRITTEN = 0L
        private val NO_SEAT = SeatNumber.None.word()

        /** One that keeps everything a loop does, its clock readings too, as long as that is at most 2 to the [doublings]: for a test. */
        fun whole(doublings: Int = WHOLE): LoopRecorder = LoopRecorder(1 shl doublings, Keeps.Everything)

        private const val WHOLE = 16
    }
}
