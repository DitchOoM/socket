package com.ditchoom.file

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.jvm.JvmField
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Where a blocking file call runs: a bounded set of threads, never the caller's and never an event loop's. At most [capacity]
 * calls are queued or running at once; one more answers [FileFailure.Busy] instead of waiting in a queue nobody sized.
 *
 * A call cannot be interrupted inside the system call, so a cancelled caller waits for it to return before it is released:
 * the buffer the call reads or writes is never freed under the kernel.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class FileLane(
    @PublishedApi internal val dispatcher: CoroutineDispatcher,
    private val capacity: Int,
) {
    @PublishedApi
    internal val inFlight = AtomicInt(0)

    /** Calls queued or running now. */
    val busy: Int get() = inFlight.load()

    /** Takes a place in the lane, or the failure that says it has none. */
    @PublishedApi
    internal fun admit(): Failure? {
        if (inFlight.addAndFetch(1) > capacity) {
            inFlight.addAndFetch(-1)
            return FileFailure.Busy
        }
        return null
    }

    /** Runs [op] on the lane; an inline function, so a value-class answer (an [Outcome]) is never boxed through a generic. */
    suspend inline fun <T> run(crossinline op: () -> Outcome<T>): Outcome<T> {
        val full = admit()
        if (full != null) return Outcome.failed(full)
        try {
            // Carried in a class: the Kotlin compiler (2.5) boxes an inline-class answer a second time when it comes back from
            // a coroutine switch through a generic, and the caller then reads an Outcome where it expects the value in it.
            return withContext(dispatcher) { Answered(op()) }.outcome
        } finally {
            inFlight.addAndFetch(-1)
        }
    }
}

/** An [Outcome] that crossed a coroutine switch. */
@PublishedApi
internal class Answered<T>(
    @JvmField val outcome: Outcome<T>,
)
