package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.DeadlineNode
import com.ditchoom.io.loop.DeadlineQueue
import com.ditchoom.io.loop.Nanos
import kotlin.jvm.JvmInline
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.TimeSource

/** An operation's place among the [RingDeadlines]: [None], or its [OperationDeadline]. */
internal sealed interface ArmedDeadline {
    /** It has no deadline, or that one is over. */
    data object None : ArmedDeadline
}

/** The deadlines measured on one clock, in the order they fall due. */
internal class ClockDeadlines(
    val marks: TimeSource.WithComparableMarks,
) {
    private val origin = marks.markNow()
    val queue = DeadlineQueue()

    /** Deadlines armed and neither passed nor disarmed. */
    var live = 0

    fun now(): Nanos = Nanos(origin.elapsedNow().inWholeNanoseconds)

    /** [mark] on the queue's scale. It reads no clock: a clock that moves meanwhile moves no deadline. */
    fun dueAt(mark: ComparableTimeMark): Nanos = Nanos((mark - origin).inWholeNanoseconds)
}

/** One operation's deadline. When it passes, the operation joins those [overdue]. */
internal class OperationDeadline(
    private val clock: ClockDeadlines,
    due: Nanos,
    private val operation: SubmissionRequest,
    private val overdue: ArrayDeque<SubmissionRequest>,
) : DeadlineNode(clock.queue, due.value),
    ArmedDeadline {
    override fun fire() {
        clock.live--
        operation.deadline = ArmedDeadline.None
        overdue.addLast(operation)
    }

    override fun release() {
        clock.live--
    }
}

/**
 * The deadlines of the operations the kernel holds, on the loop's thread only: a [DeadlineQueue] for each clock a caller's
 * configuration holds, which is one clock in an app and a simulation's own in a test. A turn looks at the earliest of each clock,
 * whatever number of operations wait, and an operation without a deadline is never looked at.
 */
internal class RingDeadlines {
    private val clocks = ArrayList<ClockDeadlines>(1)
    private val overdue = ArrayDeque<SubmissionRequest>()

    /** Arms [operation]'s deadline, if it has one. */
    fun arm(operation: SubmissionRequest) {
        val expiry =
            when (val asked = operation.expiry) {
                Expiry.Never -> return
                is Expiry.At -> asked
            }
        val clock = clockOf(expiry.marks)
        val node = OperationDeadline(clock, clock.dueAt(expiry.mark), operation, overdue)
        clock.live++
        clock.queue.arm(node)
        operation.deadline = node
    }

    /** The kernel is done with [operation]: its deadline no longer matters. */
    fun ended(operation: SubmissionRequest) {
        when (val armed = operation.deadline) {
            ArmedDeadline.None -> Unit
            is OperationDeadline -> armed.disarm()
        }
        operation.deadline = ArmedDeadline.None
    }

    /** Reads the clocks and moves every operation whose deadline has passed to the overdue ones. */
    fun expire() {
        for (i in clocks.indices) clocks[i].queue.fireDue(clocks[i].now().value)
    }

    val hasOverdue: Boolean get() = overdue.isNotEmpty()

    /** Deadlines armed that neither passed nor ended with their operation. */
    val armed: Int
        get() {
            var total = 0
            for (i in clocks.indices) total += clocks[i].live
            return total
        }

    /** The overdue operation that waits longest for its cancel, taken out. */
    fun nextOverdue(): SubmissionRequest = overdue.removeFirst()

    /** How long the loop may wait in the kernel: to the earliest deadline, and [limit] at the most. */
    fun waitWithin(limit: Duration): KernelWait {
        var nanos = limit.inWholeNanoseconds
        for (i in clocks.indices) {
            val now = clocks[i].now()
            clocks[i].queue.nextDue(now.value).fold(
                none = {},
                due = { due -> nanos = minOf(nanos, Nanos(due) - now) },
            )
        }
        return KernelWait.of(nanos)
    }

    /** The deadlines of [marks]. The kept clocks are few: one with nothing armed goes when another one comes. */
    private fun clockOf(marks: TimeSource.WithComparableMarks): ClockDeadlines {
        for (i in clocks.indices) if (clocks[i].marks === marks) return clocks[i]
        clocks.removeAll { it.live == 0 }
        return ClockDeadlines(marks).also { clocks.add(it) }
    }
}

/**
 * How long a wait in the kernel is, as its timespec says it: exact to the nanosecond, so a wait that is not over is never cut to
 * none, which would turn the loop round and round until the deadline.
 */
@JvmInline
internal value class KernelWait private constructor(
    val nanos: Long,
) {
    val seconds: Long get() = nanos / NANOS_PER_SECOND

    /** What is left of [nanos] beside the whole [seconds]. */
    val nanosOfSecond: Long get() = nanos % NANOS_PER_SECOND

    companion object {
        private const val NANOS_PER_SECOND = 1_000_000_000L

        /** A wait of [nanos], and none for a time that is over. */
        fun of(nanos: Long): KernelWait = KernelWait(maxOf(nanos, 0L))
    }
}
