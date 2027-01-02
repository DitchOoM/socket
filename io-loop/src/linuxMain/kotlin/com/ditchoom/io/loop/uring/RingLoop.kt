@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.LoopRecorder
import com.ditchoom.io.loop.reportOnThisThread
import com.ditchoom.io.loop.uring.linux.*
import kotlinx.cinterop.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The longest the loop sleeps in the kernel at a time: also what it sleeps when no operation has a deadline. */
private val LONGEST_WAIT = 1.seconds

/** The longest the loop sleeps while the kernel has not taken every prepared operation: it is offered them again then. */
private val OFFER_AGAIN_AFTER = 1.milliseconds

/**
 * One life's turns on [ring], all on the worker thread: put the queue on the ring, submit, sleep until a completion, a deadline or a
 * wake-up, cancel what expired, resume the callers of what ended. A turn's work follows what happened in it, never how many operations
 * wait ([RingOperations]).
 *
 * A caller's deadline and its cancel count also while the kernel takes no entries: what the kernel has not read ends here, and what it holds
 * is cancelled by a call that needs no entry ([cancelWithoutAnEntry]).
 *
 * However it ends ([LoopExit]), no caller is told before the kernel is done with its operation ([KernelHold]): what is in flight is cancelled
 * and its completions are read first; a ring that refuses every call is asked for each operation in the other way.
 */
internal class RingLoop(
    private val manager: IoUringEngine,
    private val life: PollerState.Running,
    private val ring: CPointer<io_uring>,
    kernel: RingKernel = RealRingKernel,
) {
    /** What the loop asks of the kernel is written down on the way ([LoopRecorder]); the other steps are written by the loop itself. */
    private val recorder = manager.recorder
    private val kernel: RingKernel = RecordingRingKernel(kernel, recorder)
    private val clock = RingClock()

    private val entries = RingEntries(ring)
    private val operations = RingOperations()
    private val waiting = WaitingOperations()
    private val deadlines = RingDeadlines()

    /** The answers of `io_uring_enter` to the wait, and to the submit: each judged on its own, by the same rule. */
    private val refusals = RingRefusals()
    private val submitRefusals = RingRefusals()

    /**
     * Whether the loop slept after a refusal in this turn already. A refused ring refuses the submit and the wait both, and one sleep
     * paces the turn: sleeping for each would take twice the 2 s before a refused ring is given up.
     */
    private var pausedThisTurn = false

    /** Set when the submit has been refused for longer than a passing shortage lasts: the turn that sees it ends the life. */
    private var refusedSubmit: AfterWait = AfterWait.GoOn

    private val cancels = RingCancels()

    /** Cancels prepared since the kernel last took everything. */
    private val cancelsPrepared = ArrayList<SubmissionRequest>()

    /** What the last wait answered. */
    private var lastWait = 0
    private var wakePoll = WakePoll.Ended
    private var wish: ReleaseWish = ReleaseWish.None

    /** The word for an operation this life's end cancels. */
    private var lastWord: (SubmissionRequest) -> Unit = CANCELLED

    private val cqePtr = nativeHeap.alloc<CPointerVar<io_uring_cqe>>()
    private val waitTime = nativeHeap.alloc<__kernel_timespec>()
    private val wakeCount = nativeHeap.alloc<eventfd_tVar>()

    /** Runs the life to its end; throws nothing. */
    fun run() {
        manager.loopRunning = true
        recorder.loopStarted(clock.now())
        val exit =
            try {
                turns()
            } catch (thrown: Throwable) {
                LoopExit.Threw(thrown)
            }
        manager.loopRunning = false
        when (exit) {
            is LoopExit.Refused -> recorder.loopGaveUp(exit.failure.errno)
            is LoopExit.Threw -> recorder.loopThrew()
            is LoopExit.Idle, LoopExit.Stopped -> recorder.loopStopped()
        }
        end(exit)
        nativeHeap.free(waitTime)
        nativeHeap.free(wakeCount)
        nativeHeap.free(cqePtr)
        clock.free()
        // As every loop of the library: an Error is told to the thread's handler besides its callers.
        if (exit is LoopExit.Threw && exit.thrown is Error) reportOnThisThread(exit.thrown)
    }

    private fun turns(): LoopExit {
        while (manager.state.value === life) {
            manager.loopTurns++
            recorder.turnBegan(manager.loopTurns, clock.now())
            manager.watch.leftIdle()
            pausedThisTurn = false
            // 0. A last-socket close may have asked for the ring.
            if (mayRelease()) return manager.handOnIdle(life, wish)

            // 1. Mark sleeping BEFORE the drain: a submission that lands after the drain sees the
            //    flag and writes the eventfd, which wakes step 4.
            manager.pollerSleeping.value = 1

            // 2. The wake-up poll, when the kernel ended it, and the queue → SQEs.
            cancels.turnBegins(quiet = lastWait == -ETIME)
            if (wakePoll == WakePoll.Ended && hasRoom()) wakePoll = manager.armWakePoll(ring)
            val preparedBefore = manager.submissionsPrepared
            val drained = takeQueued()
            recorder.drained((manager.submissionsPrepared - preparedBefore).toInt())

            // 3. One submit for the batch.
            val submitted = handOver()
            val refusedAfterSubmit = refusedSubmit
            if (refusedAfterSubmit is AfterWait.GiveUp) return LoopExit.Refused(refused(refusedAfterSubmit.errno))

            // 4. Sleep until the earliest deadline, a CQE, or an eventfd wakeup; only briefly while something waits for the kernel.
            val behind = drained == HandedOver.KernelBusy || submitted == HandedOver.KernelBusy || !cancels.isEmpty()
            val waited = waitInKernel(deadlines.waitWithin(if (behind) OFFER_AGAIN_AFTER else LONGEST_WAIT))
            lastWait = waited
            manager.pollerSleeping.value = 0
            publishTurn(waited)
            when (val ask = manager.holdingRequest.value) {
                is HoldingRequest.Asked -> ask.answer.complete(manager.describeHolding(ring, operations, waiting.size))
                HoldingRequest.None -> Unit
            }

            // 5. Complete the waiters FIRST: an operation that ended in this very turn needs no cancel for its deadline, and one that a
            //    close ended is the close's, not the deadline's. Only then is a deadline judged, and before a cancel goes for it the
            //    ring is asked for what it still holds back: a ring with deferred task work (kernel 6.1 on) posts a completion only
            //    when it is asked to, and a wait that returned for one completion has run no more of that work than it needed.
            if (waited >= 0) completeEnded()
            deadlines.expire()
            if (deadlines.hasOverdue) {
                kernel.reap(ring)
                if (io_uring_peek_cqe(ring, cqePtr.ptr) >= 0) completeEnded()
                endOverdue()
            }
            val refusedAfterCancels = refusedSubmit
            if (refusedAfterCancels is AfterWait.GiveUp) return LoopExit.Refused(refused(refusedAfterCancels.errno))

            // 7. Give a kernel that refuses to wait its time.
            when (val next = refusals.after(waited)) {
                AfterWait.GoOn -> Unit
                is AfterWait.Sleep -> pauseOnce(next.micros)
                is AfterWait.GiveUp -> return LoopExit.Refused(refused(next.errno))
            }
        }
        return LoopExit.Stopped
    }

    private fun refused(errno: Int): IoUringFailure =
        IoUringFailure(
            errno,
            "The kernel refuses this io_uring: io_uring_enter answers ${strerror(errno)?.toKString() ?: "an unknown error"} " +
                "(errno=$errno) every time. A seccomp profile that allows io_uring_setup must allow io_uring_enter too.",
        )

    /** Waits for a completion, [wait] at the most; what `io_uring_wait_cqe_timeout` answers. */
    private fun waitInKernel(wait: KernelWait): Int {
        waitTime.tv_sec = wait.seconds
        waitTime.tv_nsec = wait.nanosOfSecond
        val asked = wait.nanos
        recorder.ringWaitBegan(asked)
        return kernel.wait(ring, cqePtr.ptr, waitTime.ptr).also { recorder.ringWaitEnded(it, clock.now()) }
    }

    /**
     * Hands every prepared entry to the kernel. One call can take fewer than there are: the kernel stops behind an entry it refuses (that
     * one completes with its error), so it is called until none is left. Taking none at all means that the kernel is short of memory, or
     * wants its completions read first: the entries stay prepared, in order, for the next turn.
     *
     * A refusal is judged as the wait's is ([RingRefusals]): a shortage (`EAGAIN`, `EBUSY`, `ENOMEM`) is waited out however long it
     * lasts, and ends nothing, because the kernel may still hold memory of the operations it did not take; any other (`EBADFD`, or `EPERM`
     * from a seccomp filter) ends the life once it has lasted as long as a refused wait may. [IoUringManager.lastSubmitResult] says what
     * the last call answered.
     */
    private fun submitPrepared(): HandedOver {
        while (io_uring_sq_ready(ring) > 0u) {
            val taken = kernel.submit(ring)
            manager.lastSubmitResult = taken
            if (taken > 0) {
                submitRefusals.after(taken)
                continue
            }
            // One refusal a turn is judged: a turn asks more than once and sleeps once.
            if (taken < 0 && !pausedThisTurn) {
                when (val next = submitRefusals.after(taken)) {
                    AfterWait.GoOn -> Unit
                    is AfterWait.Sleep -> pauseOnce(next.micros)
                    is AfterWait.GiveUp -> refusedSubmit = next
                }
            }
            return HandedOver.KernelBusy
        }
        return HandedOver.Everything
    }

    /** [submitPrepared], and when the kernel takes nothing, what is to be cancelled is cancelled without it. */
    private fun handOver(): HandedOver {
        val handed = submitPrepared()
        if (handed == HandedOver.KernelBusy) cancelWithoutAnEntry()
        cancelsPrepared.clear()
        return handed
    }

    /**
     * The kernel takes no entries, and a cancel among them would wait with the rest for as long as that lasts. An operation whose entry
     * the kernel has not read is ended here, its entry made void. One it holds is cancelled by [RingKernel.cancelNow]; its completion then
     * comes as always. Where the kernel has no such call, or the operation is running, the cancel stays due.
     */
    private fun cancelWithoutAnEntry() {
        for (cancel in cancelsPrepared) {
            if (entries.taken(cancel)) continue
            operations.take(cancel.userData) { untaken ->
                entries.void(untaken, manager.nextUserData())
                cancels.ask(untaken)
            }
        }
        var cancelled = 0
        repeat(cancels.dueCount) {
            val cancel = cancels.next()
            operations.find(targetOf(cancel)) { operation ->
                when {
                    !entries.taken(operation) -> {
                        entries.void(operation, manager.nextUserData())
                        operations.take(operation.userData) { ended(it, -ECANCELED) }
                    }
                    kernelHoldAfter(kernel.cancelNow(ring, operation.userData, KernelWait.of(0))) == KernelHold.LetGo -> cancelled++
                    else -> cancels.askAgain(cancel)
                }
            }
        }
        if (cancelled > 0) kernel.reap(ring)
    }

    private fun targetOf(cancel: SubmissionRequest): Long =
        when (val aim = cancel.aim) {
            is CancelAim.Cancels -> aim.target
            CancelAim.Nothing -> cancel.userData
        }

    /** The sleep after a refusal, unless this turn slept already. */
    private fun pauseOnce(micros: Int) {
        if (pausedThisTurn) return
        pausedThisTurn = true
        kernel.pause(micros)
    }

    /** Whether the submission queue has a free place, once a full one was handed to the kernel. */
    private fun hasRoom(): Boolean {
        if (io_uring_sq_space_left(ring) > 0u) return true
        submitPrepared()
        return io_uring_sq_space_left(ring) > 0u
    }

    /**
     * Whether the ring goes now: a last close asked for it, no socket is open and nothing is in flight. What is queued when the ask
     * is seen was sent before it, so it is taken in first.
     *
     * An operation somebody waits for can last, so its closer is told no at once, and the ring goes when the operation is over. What
     * nobody waits for (a cancel, a wake-up, such as a close sends itself) ends within a turn or two, so the closer waits for it.
     */
    private fun mayRelease(): Boolean {
        when (val asked = life.idleRelease.getAndSet(IdleReleaseSlot.None)) {
            IdleReleaseSlot.None, IdleReleaseSlot.Ended -> Unit
            is IdleReleaseSlot.Asked -> {
                // Two closers in a row: the later one stands for both.
                wish.answer(IdleRelease.Refused)
                wish = ReleaseWish.Asked(asked.answer)
            }
        }
        if (wish == ReleaseWish.None) return false
        val drained = takeQueued()
        handOver()
        if (manager.activeSocketCount.value > 0) {
            // Its own last close asks again.
            wish.answer(IdleRelease.Refused)
            wish = ReleaseWish.None
            return false
        }
        if (operations.awaited > 0 || drained == HandedOver.KernelBusy) {
            wish.answer(IdleRelease.Refused)
            wish = ReleaseWish.Kept
            return false
        }
        return operations.isEmpty() && manager.state.value === life
    }

    /**
     * Moves the queued submissions onto the ring, handing a full submission queue to the kernel on the way, so an operation never fails
     * because others came with it. What the kernel has no room for now is [setAside], in order. The caller submits the rest.
     */
    private fun takeQueued(): HandedOver {
        while (true) {
            placeCancels()
            // The place is made before the request is taken: a request taken off the queue always goes in.
            if (!hasRoom()) {
                setAside()
                return HandedOver.KernelBusy
            }
            if (waiting.takeFirst { putOnTheRing(it) }) continue
            when (val request = life.queue.tryReceive().getOrNull() ?: return HandedOver.Everything) {
                is SubmissionRequest -> putOnTheRing(request)
                is CancelAsked -> cancelAsked(request.target())
            }
        }
    }

    private fun putOnTheRing(request: SubmissionRequest) {
        // Already completed (e.g. its caller was cancelled): nothing to submit.
        if (request.deferred.isCompleted) return
        manager.submissionsPrepared++
        prepare(request)
    }

    /** The submission queue is full and the kernel takes nothing: what waits in the loop's queue is taken in, so that its deadlines and cancels count. */
    private fun setAside() {
        while (true) {
            when (val request = life.queue.tryReceive().getOrNull() ?: return) {
                is SubmissionRequest ->
                    if (!request.deferred.isCompleted) {
                        waiting.add(request)
                        deadlines.arm(request)
                    }
                is CancelAsked -> cancelAsked(request.target())
            }
        }
    }

    /** Somebody wants [target] cancelled. One the kernel never saw is over at once; one that ended needs nothing. */
    private fun cancelAsked(target: Long) {
        val waited =
            waiting.take(target) { operation ->
                deadlines.ended(operation)
                operation.deferred.complete(RingCompletion.Kernel(-ECANCELED))
            }
        if (!waited && target in operations) cancels.ask(cancelOf(target, manager.nextUserData()))
    }

    /** Puts the cancels that are due on the ring, as far as there is room. One whose operation ended meanwhile is dropped. */
    private fun placeCancels() {
        while (cancels.dueCount > 0 && hasRoom()) {
            val cancel = cancels.next()
            if (targetOf(cancel) !in operations) continue
            prepare(cancel)
            cancelsPrepared += cancel
        }
    }

    /** Fills an entry as [request]'s caller says. A caller whose preparation throws is told so; the entry it took does nothing. */
    private fun prepare(request: SubmissionRequest) {
        request.entry = entries.next
        val sqe = freeEntry(ring)
        try {
            request.prepareOp.prepare(sqe, request.userData)
        } catch (thrown: Throwable) {
            entries.void(sqe, manager.nextUserData())
            deadlines.ended(request)
            fail(request, thrown)
            return
        }
        io_uring_sqe_set_data64(sqe, request.userData.toULong())
        operations.hold(request)
        // One that waited for a place has its deadline already.
        if (request.deadline == ArmedDeadline.None) deadlines.arm(request)
    }

    /**
     * What a caller's own code threw on this thread is that caller's failure alone. An [Error] ends the loop as well, as one does
     * on every loop of the library: the callers of the other operations are told with an [IoUringFailure].
     */
    private fun fail(
        request: SubmissionRequest,
        thrown: Throwable,
    ) {
        request.deferred.completeExceptionally(thrown)
        if (thrown is Error) throw thrown
        if (request.kind == SubmissionKind.FireAndForget) reportOnThisThread(thrown)
    }

    /**
     * Cancels each operation whose deadline has passed. The operation stays held until the kernel delivers its CQE, because the kernel may
     * still hold its buffer: completing it here would let the caller free memory a later datagram is written into. One that the kernel never
     * saw is over at once.
     */
    private fun endOverdue() {
        while (deadlines.hasOverdue) {
            val overdue = deadlines.nextOverdue()
            if (overdue.deferred.isCompleted) continue
            if (waiting.take(overdue.userData) { it.deferred.complete(RingCompletion.DeadlineExpired) }) continue
            overdue.cancel = CancelState.Requested
            cancels.ask(cancelOf(overdue.userData, manager.nextUserData()))
            manager.timeoutCancelSubmitCount.incrementAndGet().let { }
        }
        placeCancels()
        handOver()
    }

    /** Reads every completion there is, after a wait that found one. */
    private fun completeEnded() {
        do {
            val cqe = cqePtr.value ?: break
            val userData = io_uring_cqe_get_data64(cqe).toLong()
            val result = cqe.pointed.res
            val flags = cqe.pointed.flags
            io_uring_cqe_seen(ring, cqe)
            if (userData == EVENTFD_USER_DATA) {
                manager.drainEventfd(wakeCount.ptr)
                // Without IORING_CQE_F_MORE the multi-shot poll has ended; the next turn arms it again.
                if (flags.toInt() and IORING_CQE_F_MORE.toInt() == 0) wakePoll = WakePoll.Ended
            } else {
                operations.take(userData) { ended(it, result) }
            }
        } while (io_uring_peek_cqe(ring, cqePtr.ptr) >= 0)
    }

    /**
     * The kernel is done with [operation]. One our deadline cancelled completes as the deadline's, a result of its own kind: -ETIMEDOUT
     * is the kernel's word for TCP giving up, and stays the kernel's. Unless data arrived before the cancel landed (result >= 0). The
     * deferred completes only now, on the CQE, so the caller frees its buffer only after the kernel is done with it.
     */
    private fun ended(
        operation: SubmissionRequest,
        result: Int,
    ) {
        deadlines.ended(operation)
        when (val aim = operation.aim) {
            is CancelAim.Cancels -> {
                if (afterCancel(result, aim.target in operations) == AfterCancel.AskAgain) cancels.askAgain(operation)
                return
            }
            CancelAim.Nothing -> Unit
        }
        if (operation.deferred.isCompleted) return
        if (operation.cancel == CancelState.LoopEnds && endedByACancel(result)) return lastWord(operation)
        val completion = completionOf(operation.cancel, result)
        if (result > 0) {
            try {
                operation.onCompleted(result)
            } catch (thrown: Throwable) {
                fail(operation, thrown)
                return
            }
        }
        operation.deferred.complete(completion)
    }

    /** Ends the life after [turns] did: nothing is told before the kernel is done with it. */
    private fun end(exit: LoopExit) {
        when (exit) {
            is LoopExit.Idle -> {
                manager.releaseRing()
                manager.closeLife(life)
                exit.wish.answer(IdleRelease.Released)
            }
            LoopExit.Stopped -> endAll(CANCELLED, ::cancelAndAwait)
            is LoopExit.Refused -> endAll({ it.deferred.completeExceptionally(exit.failure) }, {})
            is LoopExit.Threw -> {
                val failure = IoUringFailure(ECANCELED, "The io_uring loop ended: ${exit.thrown}")
                failure.addSuppressed(exit.thrown)
                endAll({ it.deferred.completeExceptionally(failure) }, ::cancelAndAwait)
            }
        }
    }

    /**
     * The state moves off this life and its queue closes, so whoever comes now starts the next one; what never reached the ring is told
     * by [tell]; what did is ended by [settle], and what that could not end is asked for one by one ([kernelKeeps]). Then the ring goes, and
     * [tell] has the word for all but those the kernel is not done with: a caller that is told gives its memory back.
     */
    private fun endAll(
        tell: (SubmissionRequest) -> Unit,
        settle: () -> Unit,
    ) {
        lastWord = tell
        manager.endLife(life, tell)
        while (waiting.takeFirst { tell(it) }) Unit
        wish.answer(IdleRelease.Released)
        settle()
        val kept = kernelKeeps()
        manager.releaseRing()
        manager.keepFor(kept)
        for (left in heldNow()) if (left !in kept && !left.deferred.isCompleted) tell(left)
    }

    private fun heldNow(): List<SubmissionRequest> =
        ArrayList<SubmissionRequest>(operations.size).also { all -> operations.forEach { operation -> all += operation } }

    /**
     * Cancels every operation in flight and reads completions until none is held. The kernel ends a cancelled socket operation at once;
     * one it is carrying out (a read of a file) ends when it is done. Stops early when the kernel no longer answers.
     */
    private fun cancelAndAwait() {
        for (operation in heldNow()) {
            if (operation.aim != CancelAim.Nothing || operation.cancel != CancelState.NotRequested) continue
            operation.cancel = CancelState.LoopEnds
            cancels.ask(cancelOf(operation.userData, manager.nextUserData()))
        }
        while (!operations.isEmpty()) {
            pausedThisTurn = false
            recorder.turnBegan(manager.loopTurns, clock.now())
            cancels.turnBegins(quiet = lastWait == -ETIME)
            placeCancels()
            val submitted = handOver()
            if (refusedSubmit is AfterWait.GiveUp) return
            val behind = submitted == HandedOver.KernelBusy || !cancels.isEmpty()
            val waited = waitInKernel(KernelWait.of((if (behind) OFFER_AGAIN_AFTER else LONGEST_WAIT).inWholeNanoseconds))
            lastWait = waited
            if (waited >= 0) endedAtTheEnd()
            when (val next = refusals.after(waited)) {
                AfterWait.GoOn -> Unit
                is AfterWait.Sleep -> pauseOnce(next.micros)
                is AfterWait.GiveUp -> return
            }
        }
    }

    /**
     * The operations the kernel may still work on, on a ring that no longer answers. One whose entry it never read is not among them, nor is one
     * that [RingKernel.cancelNow] ended: that call is another than the one that is refused. It is made for all of them first, and then
     * again with patience for those that were running, until one has used it up.
     */
    private fun kernelKeeps(): Set<SubmissionRequest> {
        var open = heldNow().filter { it.aim == CancelAim.Nothing && entries.taken(it) }
        for (operation in open) if (operation.cancel == CancelState.NotRequested) operation.cancel = CancelState.LoopEnds
        open = open.filter { kernelHoldAfter(kernel.cancelNow(ring, it.userData, KernelWait.of(0))) == KernelHold.NotDone }
        var patience = LONGEST_WAIT
        open =
            open.filter { operation ->
                val answer = kernel.cancelNow(ring, operation.userData, KernelWait.of(patience.inWholeNanoseconds))
                if (answer == -ETIME) patience = Duration.ZERO
                kernelHoldAfter(answer) == KernelHold.NotDone
            }
        // What completed is told as it completed: an accepted descriptor is its caller's to close.
        if (!operations.isEmpty() && io_uring_peek_cqe(ring, cqePtr.ptr) >= 0) endedAtTheEnd()
        return open.filterTo(HashSet()) { it.userData in operations }
    }

    /** [completeEnded] while the loop ends anyway: an [Error] a caller's code throws now was told to that caller and is only reported. */
    private fun endedAtTheEnd() {
        try {
            completeEnded()
        } catch (thrown: Throwable) {
            reportOnThisThread(thrown)
        }
    }

    /** Stores what a failure report reads about the loop (see [IoUringManager.loopTurns]): plain stores and a read of the ring's overflow count. */
    private fun publishTurn(waitResult: Int) {
        manager.lastWaitResult = waitResult
        manager.pendingOperations = operations.size
        manager.deadlinesArmed = deadlines.armed
        manager.operationsVisited = operations.visited
        val overflowed = ring.pointed.cq.koverflow
        if (overflowed != null) manager.completionsOverflowed = overflowed.pointed.value.toInt()
    }

    private companion object {
        val CANCELLED: (SubmissionRequest) -> Unit = { it.deferred.complete(RingCompletion.Kernel(-ECANCELED)) }
    }
}
