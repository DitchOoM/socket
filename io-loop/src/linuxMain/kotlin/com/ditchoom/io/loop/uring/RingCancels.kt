@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.io_uring_prep_cancel64
import kotlinx.coroutines.CompletableDeferred
import platform.posix.EALREADY
import platform.posix.ENOENT

// Every cancel of the ring, whoever wants it: a caller, a deadline, a close, the loop's end. This is the one file that prepares one.

/** What follows from the kernel's answer to a cancel. */
internal enum class AfterCancel {
    /** The operation ends, or has ended: its own completion says how. */
    Over,

    /** The operation was running, may wait again since, and nobody else would cancel it. */
    AskAgain,
}

/** [result] is the completion of a cancel; [targetHeld] whether its operation has still not ended. */
internal fun afterCancel(
    result: Int,
    targetHeld: Boolean,
): AfterCancel = if (result == -EALREADY && targetHeld) AfterCancel.AskAgain else AfterCancel.Over

/** Whether the kernel may still read or write what an operation gave it. */
internal enum class KernelHold {
    /** The operation is over for the kernel: its memory is the caller's again. */
    LetGo,

    /** The kernel is not done with it, or would not say: its memory must stay as it is. */
    NotDone,
}

/** The answer of [RingKernel.cancelNow]: 0 for a cancelled operation, `-ENOENT` for one that is no longer there; every other leaves the question open. */
internal fun kernelHoldAfter(result: Int): KernelHold = if (result == 0 || result == -ENOENT) KernelHold.LetGo else KernelHold.NotDone

/** The held request that cancels [target]. */
internal fun cancelOf(
    target: Long,
    userData: Long,
): SubmissionRequest =
    SubmissionRequest(
        userData,
        CompletableDeferred(),
        Expiry.Never,
        SubmissionKind.FireAndForget,
        aim = CancelAim.Cancels(target),
        prepareOp = { sqe, _ -> io_uring_prep_cancel64(sqe, target.toULong(), 0) },
    )

/**
 * The cancels that are not on the ring yet. One the kernel answered [AfterCancel.AskAgain] is asked again once the ring was quiet for one
 * short wait, or after [TURNS_BETWEEN_ASKS] turns of a busy one: an operation that runs long (a read of a slow disk) then costs a cancel now and
 * then, and not one for each turn. On the loop's thread only.
 */
internal class RingCancels {
    private val due = ArrayDeque<SubmissionRequest>()
    private val again = ArrayDeque<SubmissionRequest>()
    private var turnsWaited = 0

    /** Cancels that can go now. */
    val dueCount: Int get() = due.size

    fun isEmpty(): Boolean = due.isEmpty() && again.isEmpty()

    fun ask(cancel: SubmissionRequest) = due.addLast(cancel)

    fun askAgain(cancel: SubmissionRequest) = again.addLast(cancel)

    fun next(): SubmissionRequest = due.removeFirst()

    /** A turn begins; [quiet] says that the wait before it ended with nothing completed. */
    fun turnBegins(quiet: Boolean) {
        if (again.isEmpty()) return
        turnsWaited++
        if (!quiet && turnsWaited < TURNS_BETWEEN_ASKS) return
        turnsWaited = 0
        due.addAll(again)
        again.clear()
    }

    companion object {
        const val TURNS_BETWEEN_ASKS = 64
    }
}
