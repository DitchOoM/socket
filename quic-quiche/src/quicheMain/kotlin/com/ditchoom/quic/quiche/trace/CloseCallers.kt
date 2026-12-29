@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.trace

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.resumeOffThisThread
import com.ditchoom.io.ownWork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.shutdownReportOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** Where the caller of a close goes on once its connection is over. */
internal sealed interface CloserPlace {
    /** On its own dispatcher: it needs no thread of ours, however many callers there are. */
    data object ItsOwn : CloserPlace

    /** It has no dispatcher, so its code runs where it is woken, and may block there: on one of the [CloseCallers]' threads, kept for it. */
    class Given(
        private val by: CloseCallers,
    ) : CloserPlace {
        private val stands = AtomicReference(Stands.Waits)

        /** The caller goes on through [resume], on a thread of its own, and the place is free once that returns: the caller suspends or is done. */
        fun goesOn(resume: () -> Unit) {
            if (!stands.compareAndSet(Stands.Waits, Stands.Runs)) return
            by.run {
                try {
                    resume()
                } finally {
                    by.giveBack()
                }
            }
        }

        /** The caller left without waiting for the end, if it did. */
        fun leave() {
            if (stands.compareAndSet(Stands.Waits, Stands.Left)) by.giveBack()
        }

        private enum class Stands { Waits, Runs, Left }
    }

    /** As [Given], but every thread is taken. */
    data object NoneFree : CloserPlace
}

/**
 * The callers of a close that have no dispatcher of their own (`Dispatchers.Unconfined`, or a coroutine that was started without one). They go
 * on where they are woken and may block there, so each has a thread that no other close waits for, and [most] of them may close a recorded
 * connection at once. The next one is told so before it closes: its connection closes all the same, beside it. A caller with a dispatcher is
 * never counted: it is suspended, which takes no thread.
 */
internal class CloseCallers(
    most: Int,
    private val threads: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(most),
) {
    private val free = AtomicInt(most)
    private val beside = CoroutineScope(ownWork + SupervisorJob() + CoroutineName("quic-core/closing"))

    /**
     * Runs [close], which waits for the end at the place it is given ([Freed.await]). Where none is free the report is there at once:
     * incomplete, for what the close leaves is not seen ([ShutdownReport.Incomplete.unseen]); the close goes on beside the caller.
     */
    @OptIn(InternalSocketApi::class)
    suspend fun closing(close: suspend (CloserPlace) -> ShutdownReport): ShutdownReport =
        when (val place = placeOf(currentCoroutineContext())) {
            CloserPlace.ItsOwn -> close(place)
            is CloserPlace.Given ->
                try {
                    close(place)
                } finally {
                    place.leave()
                }
            CloserPlace.NoneFree -> {
                beside.launch { val _ = close(CloserPlace.ItsOwn) }
                shutdownReportOf(emptyList(), unseen = 1)
            }
        }

    fun placeOf(caller: CoroutineContext): CloserPlace {
        val interceptor = caller[ContinuationInterceptor]
        // One that answers for the thread it is asked on, as an immediate main dispatcher does, is asked again where it is woken.
        if (interceptor is CoroutineDispatcher && interceptor !== Dispatchers.Unconfined) return CloserPlace.ItsOwn
        while (true) {
            val now = free.load()
            if (now == 0) return CloserPlace.NoneFree
            if (free.compareAndSet(now, now - 1)) return CloserPlace.Given(this)
        }
    }

    fun giveBack() = free.update { it + 1 }

    /** [task] on a thread for it alone. Never throws: where none can be started, on one that is there. */
    fun run(task: () -> Unit) =
        try {
            threads.dispatch(EmptyCoroutineContext) { task() }
        } catch (_: Throwable) {
            ownWork.dispatch(EmptyCoroutineContext) { task() }
        }
}

/**
 * That quiche freed an ended connection and what it recorded was handed on. Whoever says so runs none of the callers' code: each goes on on its
 * own dispatcher, or at the [CloserPlace] it was given.
 */
internal class Freed {
    private val done = CompletableDeferred<Unit>()

    val isCompleted: Boolean get() = done.isCompleted

    fun complete() {
        done.complete(Unit)
    }

    suspend fun await(at: CloserPlace = CloserPlace.ItsOwn) =
        suspendCancellableCoroutine { caller ->
            val waits =
                done.invokeOnCompletion {
                    when (at) {
                        is CloserPlace.Given -> at.goesOn { caller.resumeWith(Result.success(Unit)) }
                        CloserPlace.ItsOwn, CloserPlace.NoneFree -> caller.resumeOffThisThread(Result.success(Unit))
                    }
                }
            caller.invokeOnCancellation { waits.dispose() }
        }
}
