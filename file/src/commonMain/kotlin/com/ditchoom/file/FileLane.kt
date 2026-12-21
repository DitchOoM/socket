package com.ditchoom.file

import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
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
    private val dispatcher: CoroutineDispatcher,
    private val capacity: Int,
) {
    private val inFlight = AtomicInt(0)

    /** Calls queued or running now. */
    val busy: Int get() = inFlight.load()

    suspend fun <T> run(op: () -> Outcome<T>): Outcome<T> {
        if (inFlight.incrementAndFetch() > capacity) {
            inFlight.decrementAndFetch()
            return Outcome.failed(FileFailure.Busy)
        }
        try {
            return withContext(dispatcher) { op() }
        } finally {
            inFlight.decrementAndFetch()
        }
    }
}
