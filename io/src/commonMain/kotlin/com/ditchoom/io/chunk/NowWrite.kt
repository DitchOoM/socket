@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.EngineApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LetsGo
import com.ditchoom.io.isElapsedBudget
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A link's one reusable write, for a caller that finds the link free: it writes with no suspension and no allocation, and
 * waits only for what the socket did not take at once. A caller that finds it in use, or the link busy, writes as any
 * other does ([PackingWriter.write]), so order and packing are unchanged.
 *
 * [claim] makes it one caller's until [free], which comes after that caller saw its end: the link may start another
 * caller's write before then, and must not find this one in use twice.
 */
@OptIn(ExperimentalAtomicApi::class)
@InternalIoApi
class NowWrite(
    private val writer: PackingWriter,
    private val resume: WriterResume,
) : PendingWrite(),
    LetsGo {
    private val claimed = AtomicBoolean(false)

    private var source: ReadBuffer = ReadBuffer.EMPTY_BUFFER

    override val buffer: ReadBuffer get() = detached ?: source

    /** Where the write is: in flight, in flight with its caller waiting, or over. */
    private sealed interface Progress {
        data object InFlight : Progress

        class Awaited(
            val caller: CancellableContinuation<Unit>,
        ) : Progress

        /** In flight still; its caller was cancelled and left (the write no longer reads the caller's memory), so whoever sees it over frees it. */
        data object Abandoned : Progress

        /**
         * In flight still; its caller was cancelled and waits here until the write no longer reads the caller's memory: it is over
         * (the answer is true, the caller frees it) or it goes on from a copy (false, the completion frees it).
         */
        class Cancelled(
            val leaves: CompletableDeferred<Boolean>,
        ) : Progress

        sealed interface Over : Progress

        data object Written : Over

        class Failed(
            val cause: Throwable,
        ) : Over
    }

    private val progress = AtomicReference<Progress>(Progress.InFlight)

    /** Whether this is the caller's now. */
    fun claim(): Boolean = claimed.compareAndSet(expectedValue = false, newValue = true)

    /** The claimer, done: the next caller's. */
    fun free() {
        source = ReadBuffer.EMPTY_BUFFER
        claimed.store(false)
    }

    override fun forgetSource() {
        source = ReadBuffer.EMPTY_BUFFER
    }

    /** The claimer: ready to write [bytes]. */
    fun begin(bytes: ReadBuffer) {
        source = bytes
        continuesGroup = false
        progress.store(Progress.InFlight)
        arm()
    }

    /** The claimer, once the write started: [Unit] or its [Throwable] when it is over, this while it is not. */
    fun look(): Any =
        when (val now = progress.load()) {
            Progress.Written -> Unit.also { free() }
            is Progress.Failed -> now.cause.also { free() }
            Progress.InFlight, is Progress.Awaited, Progress.Abandoned, is Progress.Cancelled -> this
        }

    /**
     * Another coroutine than the claimer, which waits in [await] or is about to and starts no other write before this returned: the write
     * goes on, and reads nothing of the caller's memory from the return on.
     */
    override suspend fun letGo() {
        if (progress.load() !is Progress.Over) writer.goOnFromCopy(this)
    }

    /** The claimer, after [look] answered this: waits for the write to be over. */
    suspend fun await() {
        try {
            suspendCancellableCoroutine<Unit> { waitsHere(it) }
        } catch (cancelled: CancellationException) {
            leave(cancelled.isElapsedBudget(), AsksWhatWent.NoOne)
            throw cancelled
        }
        seenOver()
    }

    /** As [await], within a bound: [asks] knows what went once it passed. Apart from [await], whose frame every write that waits makes. */
    suspend fun await(asks: WhatWent) {
        try {
            suspendCancellableCoroutine<Unit> { waitsHere(it) }
        } catch (cancelled: CancellationException) {
            leave(cancelled.isElapsedBudget(), asks)
            throw cancelled
        }
        seenOver()
    }

    private fun waitsHere(caller: CancellableContinuation<Unit>) {
        if (!progress.compareAndSet(Progress.InFlight, Progress.Awaited(caller))) caller.resumeWith(Result.success(Unit))
    }

    private fun seenOver() {
        val over = progress.load()
        free()
        if (over is Progress.Failed) throw over.cause
    }

    /**
     * The claimer, cancelled while the write is in flight. The write is not ended: it finishes, from a copy of what is unsent
     * where the gather reads the caller's memory in place (the caller returns only once that is settled, uncancellably, and
     * the completion frees), so the peer never sees half a message. Otherwise it leaves at once and the completion frees.
     */
    private suspend fun leave(
        expired: Boolean,
        asks: AsksWhatWent,
    ) {
        val leaves = leaving(expired, asks) ?: return
        val frees = withContext(NonCancellable) { leaves.await() }
        writer.settledForCaller(this)
        if (frees) {
            tell(asks)
            free()
        }
    }

    /** While this is the caller's still: what went of it. */
    private fun tell(asks: AsksWhatWent) {
        when (asks) {
            is WhatWent -> asks.isKnown(went())
            AsksWhatWent.NoOne -> Unit
        }
    }

    /**
     * The cancelled claimer's first step: null when it may leave now (the write was over and is freed, or the completion
     * frees it); else what to wait on: true once the write is over (then it frees), false once the write no longer reads the
     * caller's memory (the completion frees).
     */
    internal fun leaving(
        expired: Boolean = false,
        asks: AsksWhatWent = AsksWhatWent.NoOne,
    ): CompletableDeferred<Boolean>? {
        // Before the progress moves: the completion of an abandoned write gives it to the next caller.
        tell(asks)
        if (progress.load() is Progress.Over) {
            leavesOver(asks)
            return null
        }
        val waits = writer.cancelledCaller == CancelledCaller.WaitsForTheGather
        val leaves = CompletableDeferred<Boolean>()
        val cancelled = Progress.Cancelled(leaves)
        // Flagged before the progress moves: a gather's owner that finds it flagged settles it, one that does not finds Cancelled.
        if (waits) writer.abandonTaken(this, expired)
        while (true) {
            val now = progress.load()
            if (now is Progress.Over) {
                if (waits) writer.settledForCaller(this)
                leavesOver(asks)
                return null
            }
            if (progress.compareAndSet(now, if (waits) cancelled else Progress.Abandoned)) break
        }
        // The owner may have settled the write between the flag and the move to Cancelled, when nobody was told.
        if (waits && (isWithdrawn || detached != null)) settle(cancelled)
        return if (waits) leaves else null
    }

    /** The write was over as its caller left, which waits for nothing: a bound that passed as the last bytes left finds it whole. */
    private fun leavesOver(asks: AsksWhatWent) {
        tell(asks)
        free()
    }

    /** The gather's owner: the write no longer reads the caller's memory (it was copied, or taken out). */
    override fun released() {
        val now = progress.load()
        if (now is Progress.Cancelled) settle(now) else super.released()
    }

    /** The cancelled caller is told its memory is free: taken out, it frees the write itself; else the completion does. */
    private fun settle(waiting: Progress.Cancelled) {
        if (isWithdrawn) {
            waiting.leaves.complete(true)
        } else if (progress.compareAndSet(waiting, Progress.Abandoned)) {
            waiting.leaves.complete(false)
        }
    }

    override fun written() = over(Progress.Written)

    override fun failed(cause: Throwable) = over(Progress.Failed(cause))

    private fun over(end: Progress.Over) {
        when (val was = progress.exchange(end)) {
            is Progress.Awaited -> resume.resume(was.caller, Result.success(Unit))
            Progress.Abandoned -> free()
            is Progress.Cancelled -> was.leaves.complete(true)
            Progress.InFlight, is Progress.Over -> Unit
        }
    }
}
