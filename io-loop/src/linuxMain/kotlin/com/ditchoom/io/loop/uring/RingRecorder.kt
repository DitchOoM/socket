@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.readMonotonicWithoutAllocating
import com.ditchoom.io.loop.uring.linux.__kernel_timespec
import com.ditchoom.io.loop.uring.linux.io_uring
import com.ditchoom.io.loop.uring.linux.io_uring_cqe
import com.ditchoom.io.loop.uring.linux.ring_rec_copy
import com.ditchoom.io.loop.uring.linux.ring_rec_number_after
import com.ditchoom.io.loop.uring.linux.ring_rec_write
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.free
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import platform.posix.timespec
import platform.posix.usleep
import kotlin.concurrent.AtomicInt

/** What the loop did, as [RingRecorder] keeps it. The code is what the entry holds; [of] is the way back. */
internal sealed class RingStepKind(
    val code: Int,
    val label: String,
) {
    data object LoopStarted : RingStepKind(LOOP_STARTED, "loop-started")

    data object LoopStopped : RingStepKind(LOOP_STOPPED, "loop-stopped")

    /** The loop ended with the kernel's refusal: the result is the errno. */
    data object LoopGaveUp : RingStepKind(LOOP_GAVE_UP, "loop-gave-up")

    data object LoopThrew : RingStepKind(LOOP_THREW, "loop-threw")

    data object TurnBegan : RingStepKind(TURN_BEGAN, "turn-began")

    /** The queue was taken onto the ring: the argument is how many operations. */
    data object QueueDrained : RingStepKind(QUEUE_DRAINED, "queue-drained")

    /** `io_uring_submit` answered: the result is what it answered. */
    data object Submit : RingStepKind(SUBMIT, "submit")

    /** The loop asks the kernel to wait: the argument is how long, in nanoseconds. No answer after it means the kernel has not returned. */
    data object WaitBegan : RingStepKind(WAIT_BEGAN, "wait-began")

    /** The wait returned: the result is what it answered, the argument how long it was asked for. */
    data object WaitEnded : RingStepKind(WAIT_ENDED, "wait-ended")

    data object Reap : RingStepKind(REAP, "reap")

    /** A cancel by a call of its own begins: the argument is the operation's `user_data`. */
    data object CancelBegan : RingStepKind(CANCEL_BEGAN, "cancel-now-began")

    data object CancelEnded : RingStepKind(CANCEL_ENDED, "cancel-now-ended")

    /** The loop sleeps after a refusal: the argument is the microseconds. */
    data object Pause : RingStepKind(PAUSE, "pause")

    companion object {
        /** The kind of [code]. A reader asks only for an entry whose numbers agreed, which no one wrote but this recorder. */
        fun of(code: Int): RingStepKind =
            when (code) {
                LOOP_STARTED -> LoopStarted
                LOOP_STOPPED -> LoopStopped
                LOOP_GAVE_UP -> LoopGaveUp
                LOOP_THREW -> LoopThrew
                TURN_BEGAN -> TurnBegan
                QUEUE_DRAINED -> QueueDrained
                SUBMIT -> Submit
                WAIT_BEGAN -> WaitBegan
                WAIT_ENDED -> WaitEnded
                REAP -> Reap
                CANCEL_BEGAN -> CancelBegan
                CANCEL_ENDED -> CancelEnded
                PAUSE -> Pause
                else -> throw NoStepKind(code)
            }
    }
}

/** An entry held a code that no kind has: the recorder's memory was written by something else. */
internal class NoStepKind(
    val code: Int,
) : IllegalStateException()

private const val LOOP_STARTED = 1
private const val LOOP_STOPPED = 2
private const val LOOP_GAVE_UP = 3
private const val LOOP_THREW = 4
private const val TURN_BEGAN = 5
private const val QUEUE_DRAINED = 6
private const val SUBMIT = 7
private const val WAIT_BEGAN = 8
private const val WAIT_ENDED = 9
private const val REAP = 10
private const val CANCEL_BEGAN = 11
private const val CANCEL_ENDED = 12
private const val PAUSE = 13

/** One step a reader copied whole. [number] counts the steps written, from 0. */
internal class RecordedStep(
    val number: Long,
    val kind: RingStepKind,
    val turn: Long,
    val result: Int,
    val argument: Long,
    /** The monotonic clock at the last reading the loop took before the step: two a turn at most, so a step may be a little later. */
    val nanos: Long,
)

/** What [RingRecorder.snapshot] answers. */
internal sealed interface RecordingRead {
    /** The steps that were whole, oldest first; [torn] entries changed while they were copied and are not shown. */
    class Copied(
        val steps: List<RecordedStep>,
        val torn: Int,
    ) : RecordingRead

    /** The recorder's memory is freed: the engine it belonged to is gone. */
    data object Freed : RecordingRead
}

/**
 * The last steps of one engine's loop, in a ring of [CAPACITY] entries of native memory that holds numbers and nothing else: a step
 * costs a few stores, no lock and no allocation, and no text is made until a failure report asks ([describe]). It is what a hang leaves: a
 * loop that sleeps for ever in the kernel, one that spins, or one whose cleanup blocks a thread, each looks different in its last steps.
 *
 * ONE thread writes: the loop's. Entry `n mod CAPACITY` holds step `n`. The memory orders are those of a sequence lock (see `ring_rec_write`
 * in UringRing.def): a reader on any thread copies an entry between two loads of its number, and shows the copy only when both are the same
 * number and the writer was not in the middle of it. The number is stored last with release and loaded first with acquire, so a reader that
 * sees the number sees the data written before it; the data words are relaxed atomics, which cost the same as plain stores on x86 and arm64.
 * Nothing stronger is needed because there is no second writer and no reader's write: a torn copy is detected, not prevented.
 *
 * The clock is read twice a turn at most: when a turn begins ([turnBegan]) and when a wait returns ([waitEnded]). Other steps carry the
 * last reading.
 *
 * [close] frees the memory, once no reader reads, and only after the loop that writes has ended. The process's own engine is never closed.
 */
internal class RingRecorder {
    /** The ring's memory; `RingRecorderTests` marks an entry as being written through it. */
    internal val entries: CPointer<LongVar> = nativeHeap.allocArray<LongVar>(CAPACITY * WORDS)
    private val clock = nativeHeap.alloc<timespec>()

    /**
     * Each entry's address and the clock's, made once: a pointer is an object in Kotlin/Native, and one made for each step would be an
     * allocation on the loop's path.
     */
    private val slots: Array<CPointer<LongVar>> = Array(CAPACITY) { (entries + it.toLong() * WORDS)!! }
    private val clockAt: CPointer<timespec> = clock.ptr

    // Written by the loop's thread only.
    private var next = 0L
    private var turn = 0L
    private var stamp = 0L

    /** Readers inside [snapshot], and whether the memory is freed: a reader that sees it freed reads nothing. Both are sequentially consistent. */
    private val readers = AtomicInt(0)
    private val freed = AtomicInt(0)

    init {
        for (index in 0 until CAPACITY * WORDS) entries[index] = 0L
    }

    // ── the loop's thread ──

    fun loopStarted() {
        stamp = readClock()
        put(RingStepKind.LoopStarted.code, 0, 0L)
    }

    fun loopStopped() = put(RingStepKind.LoopStopped.code, 0, 0L)

    fun loopGaveUp(errno: Int) = put(RingStepKind.LoopGaveUp.code, errno, 0L)

    fun loopThrew() = put(RingStepKind.LoopThrew.code, 0, 0L)

    fun turnBegan(turnNumber: Long) {
        turn = turnNumber
        stamp = readClock()
        put(RingStepKind.TurnBegan.code, 0, 0L)
    }

    fun drained(count: Int) = put(RingStepKind.QueueDrained.code, 0, count.toLong())

    fun submitted(result: Int) = put(RingStepKind.Submit.code, result, 0L)

    fun waitBegan(askedNanos: Long) = put(RingStepKind.WaitBegan.code, 0, askedNanos)

    fun waitEnded(
        askedNanos: Long,
        result: Int,
    ) {
        stamp = readClock()
        put(RingStepKind.WaitEnded.code, result, askedNanos)
    }

    fun reaped(result: Int) = put(RingStepKind.Reap.code, result, 0L)

    fun cancelBegan(userData: Long) = put(RingStepKind.CancelBegan.code, 0, userData)

    fun cancelEnded(
        userData: Long,
        result: Int,
    ) = put(RingStepKind.CancelEnded.code, result, userData)

    fun paused(micros: Int) = put(RingStepKind.Pause.code, 0, micros.toLong())

    private fun put(
        code: Int,
        result: Int,
        argument: Long,
    ) {
        val number = next++
        ring_rec_write(
            slots[(number and MASK).toInt()],
            number + 1,
            (turn shl KIND_BITS) or code.toLong(),
            result.toLong(),
            argument,
            stamp,
        )
    }

    private fun readClock(): Long = readMonotonicWithoutAllocating(clockAt, clock)

    // ── any thread ──

    /**
     * Copies the entries from the thread that calls. [afterEachCopy] runs between an entry's copy and the check of its number, for the test
     * that forces a writer in there; it does nothing otherwise.
     */
    fun snapshot(afterEachCopy: (slot: Int) -> Unit = {}): RecordingRead {
        readers.incrementAndGet().let { }
        try {
            if (freed.value == 1) return RecordingRead.Freed
            val steps = ArrayList<RecordedStep>(CAPACITY)
            var torn = 0
            memScoped {
                val out = allocArray<LongVar>(DATA_WORDS)
                // per-byte: not a buffer; the recorder's own 512 entries, on the failure path
                for (slot in 0 until CAPACITY) {
                    val entry = slots[slot]
                    val first = ring_rec_copy(entry, out)
                    afterEachCopy(slot)
                    val after = ring_rec_number_after(entry)
                    if (first == 0L) continue
                    if (first < 0L || after != first) {
                        torn++
                        continue
                    }
                    val kind = RingStepKind.of((out[0] and KIND_MASK).toInt())
                    steps += RecordedStep(first - 1, kind, out[0] ushr KIND_BITS, out[1].toInt(), out[2], out[3])
                }
            }
            steps.sortBy { it.number }
            return RecordingRead.Copied(steps, torn)
        } finally {
            readers.decrementAndGet().let { }
        }
    }

    /** The last [last] steps as lines for a failure report, the newest last, with how long before now each was. Failure path only. */
    fun describe(last: Int = DESCRIBED): String =
        when (val read = snapshot()) {
            RecordingRead.Freed -> "  loop steps: the recorder is freed"
            is RecordingRead.Copied -> {
                val now = describedAt()
                val shown = read.steps.takeLast(last)
                buildString {
                    append(
                        "  loop steps (the last ${shown.size} of ${read.steps.size} kept, ${read.steps.lastOrNull()?.let {
                            it.number + 1
                        } ?: 0} written",
                    )
                    if (read.torn > 0) append(", ${read.torn} changed while they were read and are not shown")
                    append("):")
                    for (step in shown) {
                        append(
                            "\n    #${step.number} turn ${step.turn} ${ago(now - step.nanos)} ${step.kind.label}${detail(step)}",
                        )
                    }
                }
            }
        }

    /** A reader's own reading: the loop's timespec is the loop's alone. */
    private fun describedAt(): Long =
        memScoped {
            val reading = alloc<timespec>()
            readMonotonicWithoutAllocating(reading.ptr, reading)
        }

    private fun ago(nanos: Long): String = "${nanos / NANOS_A_MICRO}us ago"

    private fun detail(step: RecordedStep): String =
        when (step.kind) {
            RingStepKind.QueueDrained -> " operations=${step.argument}"
            RingStepKind.WaitBegan -> " asked=${step.argument}ns"
            RingStepKind.WaitEnded -> " asked=${step.argument}ns answer=${step.result}"
            RingStepKind.Submit, RingStepKind.Reap -> " answer=${step.result}"
            RingStepKind.CancelBegan -> " user_data=${step.argument}"
            RingStepKind.CancelEnded -> " user_data=${step.argument} answer=${step.result}"
            RingStepKind.Pause -> " micros=${step.argument}"
            RingStepKind.LoopGaveUp -> " errno=${step.result}"
            RingStepKind.LoopStarted, RingStepKind.LoopStopped, RingStepKind.LoopThrew, RingStepKind.TurnBegan -> ""
        }

    /** Frees the memory once no reader reads. The loop that writes has ended; a later read answers [RecordingRead.Freed]. */
    fun close() {
        if (!freed.compareAndSet(0, 1)) return
        while (readers.value > 0) usleep(CLOSE_WAIT_MICROS)
        nativeHeap.free(entries)
        nativeHeap.free(clock)
    }

    companion object {
        /** A power of two. */
        const val CAPACITY = 512
        private const val MASK = CAPACITY - 1L

        /** The number, and the four words: kind and turn, result, argument, time. */
        internal const val WORDS = 5
        private const val DATA_WORDS = 4
        private const val KIND_BITS = 8
        private const val KIND_MASK = (1L shl KIND_BITS) - 1
        private const val DESCRIBED = 32
        private const val NANOS_A_MICRO = 1_000L
        private const val CLOSE_WAIT_MICROS = 100u
    }
}

/** The recorder between the loop and its kernel: what the loop asks of the kernel is written down, and the kernel's answer with it. */
internal class RecordingRingKernel(
    private val kernel: RingKernel,
    private val recorder: RingRecorder,
) : RingKernel {
    override fun submit(ring: CPointer<io_uring>): Int = kernel.submit(ring).also { recorder.submitted(it) }

    /** The loop writes the wait down itself, where it holds the time it asks for: reading it back from the kernel's structure would make an object. */
    override fun wait(
        ring: CPointer<io_uring>,
        completion: CPointer<CPointerVar<io_uring_cqe>>,
        timeout: CPointer<__kernel_timespec>,
    ): Int = kernel.wait(ring, completion, timeout)

    override fun reap(ring: CPointer<io_uring>): Int = kernel.reap(ring).also { recorder.reaped(it) }

    override fun pause(micros: Int) {
        recorder.paused(micros)
        kernel.pause(micros)
    }

    override fun cancelNow(
        ring: CPointer<io_uring>,
        userData: Long,
        patience: KernelWait,
    ): Int {
        recorder.cancelBegan(userData)
        return kernel.cancelNow(ring, userData, patience).also { recorder.cancelEnded(userData, it) }
    }
}
