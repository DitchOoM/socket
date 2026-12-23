@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import kotlinx.coroutines.CompletableDeferred

/** Whether a cancel has been submitted for an operation the kernel holds, and what for. */
internal sealed interface CancelState {
    data object NotRequested : CancelState

    /** The operation's deadline passed. */
    data object Requested : CancelState

    /** The loop ends: the operation has no deadline to blame. */
    data object LoopEnds : CancelState
}

/** What a held operation is for: [Nothing] but its own work, or the cancel of another ([RingCancels]). */
internal sealed interface CancelAim {
    data object Nothing : CancelAim

    /** A cancel of the operation [target]. */
    class Cancels(
        val target: Long,
    ) : CancelAim
}

/** What a caller hands to the running loop, from any thread. */
internal sealed interface LoopRequest

/**
 * The operation [target] names is to be cancelled. The loop reads [target] when it takes the request, behind everything that was sent before
 * it: an operation that names itself while the loop prepares it is found.
 */
internal class CancelAsked(
    val target: () -> Long,
) : LoopRequest

/**
 * An operation on its way to the ring, sent from any thread, and then one the kernel holds, until its completion. [cancel],
 * [deadline] and [entry] are the loop's own and are touched on its thread only.
 *
 * The loop keeps it until the kernel's completion arrives, also after it asked for a cancel: a buffer handed to io_uring is freed
 * by the caller only after the kernel is done with it.
 */
internal class SubmissionRequest(
    val userData: Long,
    val deferred: CompletableDeferred<RingCompletion>,
    val expiry: Expiry,
    val kind: SubmissionKind,
    val onCompleted: (result: Int) -> Unit = NoCompletion,
    val aim: CancelAim = CancelAim.Nothing,
    val prepareOp: SqePreparer,
) : LoopRequest {
    var cancel: CancelState = CancelState.NotRequested
    var deadline: ArmedDeadline = ArmedDeadline.None

    /** The place in the submission queue's count of the entry that carries it, once it is prepared: see [RingEntries]. */
    var entry: UInt = 0u
}

/**
 * The operations the kernel holds, by `user_data`. On the loop's thread only.
 *
 * There can be as many as there are open sockets, so a turn of the loop never walks them: [forEach] counts every operation it hands
 * out in [visited], and a test holds the count of a turn at none.
 */
internal class RingOperations {
    private val held = HashMap<Long, SubmissionRequest>()

    /** Operations handed out by [forEach] so far. */
    var visited = 0L
        private set

    /** Held operations somebody waits for; the others are cancels and wake-ups, which end by themselves. */
    var awaited = 0
        private set

    val size: Int get() = held.size

    fun isEmpty(): Boolean = held.isEmpty()

    operator fun contains(userData: Long): Boolean = held.containsKey(userData)

    /** Runs [found] with the operation of [userData], if it is held. */
    inline fun find(
        userData: Long,
        found: (SubmissionRequest) -> Unit,
    ) {
        held[userData]?.let(found)
    }

    fun hold(operation: SubmissionRequest) {
        held[operation.userData] = operation
        if (operation.kind == SubmissionKind.Awaited) awaited++
    }

    /** Runs [ended] with the operation of [userData] once it is taken out; the completion of a deadline's cancel names none. */
    inline fun take(
        userData: Long,
        ended: (SubmissionRequest) -> Unit,
    ) {
        val operation = held.remove(userData) ?: return
        if (operation.kind == SubmissionKind.Awaited) awaited--
        ended(operation)
    }

    /** Every held operation: for a failure report and for the loop's end, never for a turn. */
    inline fun forEach(each: (SubmissionRequest) -> Unit) {
        for (operation in held.values) {
            visited++
            each(operation)
        }
    }
}

/**
 * Operations the loop took off its queue while the submission queue had no place, in the order they came. The kernel knows nothing of them,
 * so a cancel or a deadline ends one at once. On the loop's thread only.
 */
internal class WaitingOperations {
    private val waiting = LinkedHashMap<Long, SubmissionRequest>()

    val size: Int get() = waiting.size

    fun add(operation: SubmissionRequest) {
        waiting[operation.userData] = operation
    }

    /** Runs [ended] with the operation of [userData], taken out, if it waits here; answers whether it did. */
    inline fun take(
        userData: Long,
        ended: (SubmissionRequest) -> Unit,
    ): Boolean {
        val operation = waiting.remove(userData) ?: return false
        ended(operation)
        return true
    }

    /** Runs [next] with the one that waits longest, taken out; answers whether there was one. */
    inline fun takeFirst(next: (SubmissionRequest) -> Unit): Boolean {
        val each = waiting.values.iterator()
        if (!each.hasNext()) return false
        val operation = each.next()
        each.remove()
        next(operation)
        return true
    }
}
