package com.ditchoom.file

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * Where a blocking file call runs: a bounded set of threads, never the caller's and never an event loop's. At most [capacity]
 * calls are queued or running at once; one more answers [FileFailure.Busy] instead of waiting in a queue nobody sized.
 *
 * A call cannot be interrupted inside the system call, so a cancelled caller waits for it to return before it is released:
 * the buffer the call reads or writes is never freed under the kernel.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class FileLane private constructor(
    @PublishedApi internal val dispatcher: CoroutineDispatcher,
    private val capacity: Int,
    @PublishedApi internal val inFlight: AtomicInt,
) {
    constructor(dispatcher: CoroutineDispatcher, capacity: Int) : this(dispatcher, capacity, AtomicInt(0))

    /**
     * A view of this lane that runs one call at a time, in the order they came, on the same threads and out of the same [capacity]:
     * what appends to one file need, whose place in it is read after the write.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun oneAtATime(): FileLane = FileLane(dispatcher.limitedParallelism(1), capacity, inFlight)

    /** Calls queued or running now. */
    val busy: Int get() = inFlight.load()

    /** Takes a place in the lane, or the failure that says it has none. */
    @PublishedApi
    internal fun admit(): Boolean {
        while (true) {
            val now = inFlight.load()
            // A call that is refused was never counted: it takes no place from another, not for a moment.
            if (now >= capacity) return false
            if (inFlight.compareAndSet(now, now + 1)) return true
        }
    }

    /**
     * Starts [op] on the lane without waiting for it, if there is a place: false when the lane is full (the caller goes without).
     * Nothing waits for it but whoever [op] answers to; it must not throw.
     */
    fun launch(op: () -> Unit): Boolean {
        if (!admit()) return false
        try {
            dispatcher.dispatch(
                EmptyCoroutineContext,
                Runnable {
                    try {
                        op()
                    } finally {
                        inFlight.addAndFetch(-1).let { }
                    }
                },
            )
        } catch (e: Exception) {
            inFlight.addAndFetch(-1).let { }
            return false
        }
        return true
    }

    /** Runs [op], which waits on no thread of the lane, in one of the lane's places: [capacity] bounds the calls whoever does them. */
    inline fun <T> beside(op: () -> Outcome<T, Failure>): Outcome<T, Failure> {
        if (!admit()) return Outcome.failed(FileFailure.Busy)
        try {
            return op()
        } finally {
            inFlight.addAndFetch(-1).let { }
        }
    }

    /** Runs [op] on the lane; an inline function, so a value-class answer (an [Outcome]) is never boxed through a generic. */
    suspend inline fun <T> run(crossinline op: () -> Outcome<T, Failure>): Outcome<T, Failure> {
        if (!admit()) return Outcome.failed(FileFailure.Busy)
        try {
            return withContext(dispatcher) { op() }
        } finally {
            inFlight.addAndFetch(-1).let { }
        }
    }

    /**
     * Runs [op] on the lane's threads whatever else is there, for a cancelled caller too: a close, which must happen, and which can wait for a
     * network volume or a device's shared storage to take what was written. The shield is the outer block and the hop to the lane's thread
     * the inner one, not `NonCancellable + dispatcher` in one context.
     */
    suspend fun <T> always(op: () -> Outcome<T, Failure>): Outcome<T, Failure> =
        withContext(NonCancellable) { withContext(dispatcher) { op() } }

    /**
     * As [run], for an [op] that makes something its caller has to let go of (an open file, a lock, a buffer). A caller cancelled while [op]
     * runs is resumed with its cancellation and never sees what was made, so that goes to [giveBack] here. What [giveBack] answers is dropped by the
     * lambdas that close: the caller left and nothing was written through what was made, so no one is left to tell.
     */
    suspend inline fun <T> make(
        crossinline giveBack: suspend (T) -> Unit,
        crossinline op: () -> Outcome<T, Failure>,
    ): Outcome<T, Failure> {
        var made: Outcome<T, Failure> = Outcome.failed(FileFailure.Closed)
        try {
            return run {
                val answer = op()
                made = answer
                answer
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { made.fold({ giveBack(it) }, { }) }
            throw e
        }
    }
}
