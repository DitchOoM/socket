@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

// What a failure report says of the loop: its own counters and what it holds on the ring. Failure path only.

/** How long a failure report waits for the loop to describe what it holds. */
private val HOLDING_WAIT = 3.seconds

/** The loop's own state for a failure report: is it turning, what it holds and has not yet picked up. */
internal fun IoUringEngine.loopLine(): String =
    "loop: running=$loopRunning turns=$loopTurns lastWaitResult=$lastWaitResult lastSubmitResult=$lastSubmitResult " +
        "pendingOperations=$pendingOperations deadlinesArmed=$deadlinesArmed submissionsIssued=${nextUserDataCounter.value - 1} " +
        "prepared=$submissionsPrepared queueEmpty=$submissionQueueIsEmpty " +
        "wakeups(written=${wakeupsWritten.value} drained=$wakeupsDrained) cqOverflow=$completionsOverflowed " +
        "keptForTheKernel=${keptForTheKernel.size} " +
        "(best-effort: counters the loop thread stores, read without ordering)"

internal fun IoUringEngine.loopLineOrWhyNot(): String =
    try {
        loopLine()
    } catch (e: Throwable) {
        "loop: unreadable ($e)"
    }

/** Keeps [operations], which the kernel is not done with, and their callers' memory with them: see [IoUringEngine.keptForTheKernel]. */
internal fun IoUringEngine.keepFor(operations: Set<SubmissionRequest>) {
    if (operations.isEmpty()) return
    while (true) {
        val seen = kept.value
        if (kept.compareAndSet(seen, seen + operations)) break
    }
    reportToStderr(
        "io_uring: the kernel refuses this ring and does not say that it is done with ${operations.size} operation(s): " +
            "their buffers are kept and their callers wait on",
    )
}

/**
 * What the loop holds on the ring, each operation with its kind, descriptor, buffer address, deadline and age, written by the
 * loop's own thread (only it may read its table). Failure path only: the normal path pays the loop's one load of
 * [holdingRequest] a turn. A loop that does not answer within [HOLDING_WAIT] is itself the finding: its thread is not turning.
 */
internal fun IoUringEngine.holdingReport(): String {
    if (!loopRunning) return "  holds: no loop is running"
    if (isOnPollerThread()) return "  holds: asked on the loop's own thread, which cannot answer itself"
    val answer = CompletableDeferred<String>()
    val ask = HoldingRequest.Asked(answer)
    if (!holdingRequest.compareAndSet(HoldingRequest.None, ask)) return "  holds: another report is asking"
    try {
        writeWakeup()
        return runBlocking { withTimeoutOrNull(HOLDING_WAIT) { answer.await() } }
            ?: "  holds: the loop did not answer within $HOLDING_WAIT (its thread is not turning)"
    } finally {
        holdingRequest.compareAndSet(ask, HoldingRequest.None).let { }
    }
}
