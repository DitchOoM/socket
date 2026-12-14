package com.ditchoom.testkit.flight

import com.ditchoom.trace.CallbackAllocated
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.KeepStart
import com.ditchoom.trace.LoopCallbackWatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

/** A callback run on an event loop's thread allocated over the budget: [allocated], each with its connection, its code and its bytes. */
class LoopAllocationError(
    val allocated: List<CallbackAllocated>,
) : AssertionError(
        allocated.joinToString("\n") {
            "${it.code} of connection ${it.connection} allocated ${it.bytes} B in one call, over its budget of ${it.budget} B"
        },
    )

/**
 * Runs [body] with every callback on a loop's thread measured, then fails with [LoopAllocationError] if one allocated more than
 * [budgetBytes] (default 0: a callback that allocates nothing) in a call. For a team that enforces zero allocation on its
 * own loop callbacks in its own tests. Measured where the platform counts a thread's allocation (the JVM); elsewhere nothing is
 * measured, and nothing fails.
 */
suspend fun <T> failOnLoopAllocation(
    budgetBytes: Long = 0L,
    body: suspend () -> T,
): T {
    val keeping = FlightEvidence.keep()
    val before = LoopCallbackWatch.set(budgetBytes, sampleEvery = 1)
    try {
        val already = allocated().size
        val result = body()
        // A callback's evidence is kept as it returns, on the loop's thread: real time, whatever clock the test runs on.
        withContext(Dispatchers.Default) { delay(LAST_CALL) }
        val over = allocated().drop(already)
        if (over.isNotEmpty()) throw LoopAllocationError(over)
        return result
    } finally {
        LoopCallbackWatch.restore(before)
        if (keeping is KeepStart.Started) FlightEvidence.release()
    }
}

private fun allocated(): List<CallbackAllocated> = FlightEvidence.kept().filterIsInstance<CallbackAllocated>()

private val LAST_CALL = 50.milliseconds
