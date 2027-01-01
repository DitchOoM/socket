@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.LookClock
import com.ditchoom.io.loop.uring.linux.__kernel_timespec
import com.ditchoom.io.loop.uring.linux.io_uring
import com.ditchoom.io.loop.uring.linux.io_uring_cqe
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.get
import kotlinx.cinterop.pointed
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import platform.posix.EALREADY
import platform.posix.ETIME
import platform.posix.usleep
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicLong
import kotlin.concurrent.AtomicReference
import kotlin.time.Duration.Companion.seconds

/**
 * The calls of a ring's loop on a script: the real kernel answers unless the script says otherwise, a pause is only noted (the
 * loop does not sleep), and a hook sees every wait, submit and completion on the loop's thread. What a test needs from a refusing,
 * busy or surprising kernel then happens in the order the script gives, whatever the speed of the machine.
 */
internal class ScriptedKernel : RingKernel {
    /** How many `io_uring_submit` calls answer [submitFailure] and do not reach the kernel; [FOREVER] for all. */
    val submitFailures = AtomicInt(0)
    private val submitFailure = AtomicInt(0)

    /** Submits fail while the loop's turn is no later than this one. */
    val failThroughTurn = AtomicLong(-1L)

    /** The wait answers [waitFailure] when this is set, and does not reach the kernel. */
    private val waitFails = AtomicInt(0)
    private val waitFailure = AtomicInt(0)

    val waitCalls = AtomicInt(0)

    /** What every wait does instead of asking the kernel: only the self-test of the hang evidence sets it ([HangOnPurposeTests]). */
    val hang = AtomicReference<Hang>(Hang.None)

    /** What the last wait was asked for, in nanoseconds. */
    val lastWaitNanos = AtomicLong(0L)
    private val paused = AtomicReference<List<Int>>(emptyList())

    /** The sleeps the loop took after a refusal, in microseconds, in order. */
    val pauses: List<Int> get() = paused.value

    /** Runs on the loop's thread when a wait begins, with the number of waits so far. */
    val onWait = AtomicReference<(Int) -> Unit> { }

    /** Runs on the loop's thread after a wait, with its answer. */
    val afterWait = AtomicReference<(Int) -> Unit> { }

    /** Runs on the loop's thread after a submit, with its answer. */
    val afterSubmit = AtomicReference<(Int) -> Unit> { }

    /** Told of every completion the kernel posted, with its result, before the loop reads it. */
    val onCompletion = AtomicReference<(Long, Int) -> Unit> { _, _ -> }

    /**
     * How many of the next cancels the kernel answers with `-EALREADY` while their operation waits on, as it answers one that came while the
     * operation was running. Such a cancel names nobody when it reaches the kernel, and the answer to it is written over.
     */
    val cancelsThatComeTooEarly = AtomicInt(0)
    private val tooEarly = AtomicReference<Set<Long>>(emptySet())

    /** What the loop is told for a cancel by a call of its own ([RingKernel.cancelNow]); [ASK_THE_KERNEL] leaves that to the kernel. */
    val cancelNowAnswer = AtomicInt(ASK_THE_KERNEL)
    val cancelNowCalls = AtomicInt(0)

    /** Completions up to this place in the queue's count were seen. */
    private var completionsSeen = 0u
    private var ringSeen: CPointer<io_uring>? = null

    /** The turns of the engine whose loop this kernel answers, read on the loop's thread: [withKernel] says which. */
    private val owner = AtomicReference<IoUringEngine?>(null)

    fun answersTo(engine: IoUringEngine) {
        owner.value = engine
    }

    private fun turns(): Long = owner.value?.loopTurns ?: 0L

    /** Returns when the loop goes to wait and [holds], which the loop's thread reads. */
    suspend fun awaitAWaitWhen(holds: () -> Boolean) {
        val reached = CompletableDeferred<Unit>()
        onWait.value = { if (holds()) reached.complete(Unit) }
        withTimeout(10.seconds) { reached.await() }
        onWait.value = { }
    }

    private val log = AtomicReference<List<String>>(emptyList())

    /** What the loop asked of the kernel and read from it, in order: for the message of a test that failed. */
    val events: List<String> get() = log.value

    private fun note(what: String) {
        while (true) {
            val seen = log.value
            if (log.compareAndSet(seen, seen + "t${turns()} $what")) return
        }
    }

    fun failSubmits(
        result: Int,
        times: Int,
    ) {
        submitFailure.value = result
        submitFailures.value = times
    }

    /** The kernel answers for itself again: what a test that failed midway leaves must not keep a loop from seeing that its engine was stopped. */
    fun lift() {
        submitFailures.value = 0
        failThroughTurn.value = -1L
        waitFails.value = 0
        cancelNowAnswer.value = ASK_THE_KERNEL
    }

    fun failWaits(result: Int) {
        waitFailure.value = result
        waitFails.value = 1
    }

    override fun submit(ring: CPointer<io_uring>): Int {
        val result =
            if (submitFailures.value > 0 || turns() <= failThroughTurn.value) {
                if (submitFailures.value > 0 && submitFailures.value != FOREVER) submitFailures.decrementAndGet()
                refused(submitFailure.value)
            } else {
                misdirectCancels(ring)
                val from =
                    ring.pointed.sq.khead!!
                        .pointed.value
                RealRingKernel.submit(ring).also { countCancels(ring, from) }
            }
        note("submit=$result")
        afterSubmit.value(result)
        return result
    }

    override fun wait(
        ring: CPointer<io_uring>,
        completion: CPointer<CPointerVar<io_uring_cqe>>,
        timeout: CPointer<__kernel_timespec>,
    ): Int {
        val calls = waitCalls.incrementAndGet()
        lastWaitNanos.value = timeout.pointed.tv_sec * 1_000_000_000L + timeout.pointed.tv_nsec
        onWait.value(calls)
        when (hang.value) {
            Hang.None -> Unit
            Hang.WaitSleepsForEver -> {
                note("wait(${lastWaitNanos.value}ns) sleeps for ever")
                while (true) usleep(SLEEP_OF_A_HANG_MICROS)
            }
            // No note: a loop that turns this fast would fill the log.
            Hang.WaitReturnsAtOnce -> return -ETIME
        }
        val result = if (waitFails.value == 1) refused(waitFailure.value) else RealRingKernel.wait(ring, completion, timeout)
        note("wait(${lastWaitNanos.value}ns)=$result")
        seeCompletions(ring)
        afterWait.value(result)
        return result
    }

    override fun reap(ring: CPointer<io_uring>): Int = RealRingKernel.reap(ring).also { seeCompletions(ring) }

    override fun cancelNow(
        ring: CPointer<io_uring>,
        userData: Long,
        patience: KernelWait,
    ): Int {
        cancelNowCalls.incrementAndGet()
        val scripted = cancelNowAnswer.value
        val result = if (scripted == ASK_THE_KERNEL) RealRingKernel.cancelNow(ring, userData, patience) else scripted
        note("cancelNow($userData)=$result")
        return result
    }

    /** Has the next cancels on their way to the kernel name nobody. */
    private fun misdirectCancels(ring: CPointer<io_uring>) {
        val queue = ring.pointed.sq
        var at = queue.khead!!.pointed.value
        while (at != queue.sqe_tail && cancelsThatComeTooEarly.value > 0) {
            val entry = queue.sqes!![(at and queue.ring_mask).toInt()]
            if (entry.opcode.toInt() == ASYNC_CANCEL) {
                entry.addr = NOBODY
                tooEarly.value += entry.user_data.toLong()
                cancelsThatComeTooEarly.decrementAndGet()
            }
            at++
        }
    }

    /** Cancels the kernel has taken. */
    val cancelsTaken = AtomicInt(0)

    private fun countCancels(
        ring: CPointer<io_uring>,
        from: UInt,
    ) {
        val queue = ring.pointed.sq
        var at = from
        while (at != queue.khead!!.pointed.value) {
            if (queue.sqes!![(at and queue.ring_mask).toInt()].opcode.toInt() == ASYNC_CANCEL) cancelsTaken.incrementAndGet()
            at++
        }
    }

    private fun seeCompletions(ring: CPointer<io_uring>) {
        val queue = ring.pointed.cq
        if (ringSeen != ring) {
            ringSeen = ring
            completionsSeen = queue.khead!!.pointed.value
        }
        val tail = queue.ktail!!.pointed.value
        while (completionsSeen != tail) {
            val completion = queue.cqes!![(completionsSeen and queue.ring_mask).toInt()]
            val userData = completion.user_data.toLong()
            if (userData in tooEarly.value) {
                tooEarly.value -= userData
                completion.res = -EALREADY
            }
            note("completion($userData)=${completion.res}")
            onCompletion.value(userData, completion.res)
            completionsSeen++
        }
    }

    override fun pause(micros: Int) {
        while (true) {
            val seen = paused.value
            if (paused.compareAndSet(seen, seen + micros)) {
                return
            }
        }
    }

    /**
     * The scripted refusal after which the kernel answers for itself again, so a loop that never gave up on a refusal it should have
     * judged sees its operation end with a result, and the test is red where it would hang or spin. The right loop gives up long before it.
     */
    val liftAfterRefusals = AtomicInt(Int.MAX_VALUE)
    private val refusals = AtomicInt(0)

    private fun refused(answer: Int): Int {
        if (refusals.incrementAndGet() >= liftAfterRefusals.value) lift()
        return answer
    }

    companion object {
        const val FOREVER = Int.MAX_VALUE
        const val ASK_THE_KERNEL = Int.MAX_VALUE

        /** `IORING_OP_ASYNC_CANCEL`. */
        private const val ASYNC_CANCEL = 14
        private const val NOBODY = ULong.MAX_VALUE
    }
}

/** A wait that never ends as the kernel's does: the forms of the hang the self-test makes on purpose. */
internal sealed interface Hang {
    data object None : Hang

    /** The loop's thread sleeps inside the wait and never returns. */
    data object WaitSleepsForEver : Hang

    /** The wait answers `-ETIME` at once, so the loop turns as fast as it can and never rests. */
    data object WaitReturnsAtOnce : Hang
}

private const val SLEEP_OF_A_HANG_MICROS = 100_000u

/**
 * Runs [test] on an engine of its own whose loops ask [kernel]; the loop that ends the test is stopped at the end. The process's engine is
 * not touched.
 */
internal suspend fun withKernel(
    kernel: ScriptedKernel,
    looks: LookClock = LookClock.Process,
    test: suspend (IoUringEngine) -> Unit,
) {
    val engine = IoUringEngine(kernel, IoUringManager.engine.queueInit, looks)
    kernel.answersTo(engine)
    scripted.value = engine to kernel
    try {
        test(engine)
    } finally {
        kernel.lift()
        engine.cleanup()
    }
}

/** The sleeps a ring refused for good is given before its loop ends with the refusal: the doubling to 64 ms, then 64 ms until 2 s are counted. */
internal val SLEEPS_BEFORE_GIVING_UP: List<Int> =
    listOf(1_000, 2_000, 4_000, 8_000, 16_000, 32_000) + List(31) { 64_000 }
