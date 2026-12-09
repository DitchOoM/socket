package com.ditchoom.socket.testkit.flight

import com.ditchoom.socket.trace.BlockedLoop
import com.ditchoom.socket.trace.FlightEvidence
import com.ditchoom.socket.trace.KeepStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

/** Application code blocked an event loop's thread: [blocked], each with its connection, its code and for how long. */
class LoopBlockedError(
    val blocked: List<BlockedLoop>,
) : AssertionError(blocked.joinToString("\n") { "${it.loop} was held for ${it.held} by ${it.code} of connection ${it.connection}" })

/**
 * Runs [body], then fails with [LoopBlockedError] if code it ran on a connection's own dispatcher held that loop's thread
 * past the loop's bound (100 ms): a blocking call, or a computation with no pause.
 */
suspend fun <T> failOnBlocking(body: suspend () -> T): T {
    val keeping = FlightEvidence.keep()
    try {
        val before = blockedLoops().size
        val result = body()
        // A step resumes [body] before it returns, and is kept only as it returns: real time, whatever clock the test runs on.
        withContext(Dispatchers.Default) { delay(LAST_STEP) }
        val blocked = blockedLoops().drop(before)
        if (blocked.isNotEmpty()) throw LoopBlockedError(blocked)
        return result
    } finally {
        if (keeping is KeepStart.Started) FlightEvidence.release()
    }
}

private fun blockedLoops(): List<BlockedLoop> = FlightEvidence.kept().filterIsInstance<BlockedLoop>()

private val LAST_STEP = 50.milliseconds
