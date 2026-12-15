package com.ditchoom.testkit

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.OpenedHere
import com.ditchoom.buffer.StrictBorrows
import com.ditchoom.buffer.pool.openSegmentsOf

/**
 * [strictSegments] found borrowed bytes misused: [misuses] (a release that raced a read on another thread, each thrown where it
 * happened too) and [leaked] (byte segments opened in the block and never closed, each with the stack that opened them). Both
 * are attached as suppressed exceptions, so the report shows every site.
 */
class StrictSegmentsError internal constructor(
    val misuses: List<Throwable>,
    val leaked: List<OpenedHere>,
) : AssertionError(
        buildString {
            if (misuses.isNotEmpty()) append("${misuses.size} release(s) while a read was under way")
            if (misuses.isNotEmpty() && leaked.isNotEmpty()) append("; ")
            if (leaked.isNotEmpty()) append("${leaked.size} byte segments opened and never closed (allocation sites attached)")
        },
    ) {
    init {
        misuses.forEach { addSuppressed(it) }
        leaked.forEach { addSuppressed(it) }
    }
}

/**
 * Runs [body] with borrowed bytes in strict mode, then fails with [StrictSegmentsError] if they were misused:
 * - every read of `ByteSegments` and of a loop callback's codec view pins it, so a close (or the callback's return) that races
 *   a read on another thread throws `ReleasedWhileInUse` where it happens, every time, instead of only when the cheap
 *   generation check happens to see it;
 * - every `ByteSegments` opened in [body] records where, and one still open when [body] returns fails the test with that
 *   site: a forgotten `close()`, or a `retain()` never closed.
 *
 * Close what the test opened (connections included) before [body] returns. Off in production, and outside this block: the
 * pins and the recorded stacks cost only here. Not nested, and not for tests running at once in one process.
 */
@OptIn(InternalBufferApi::class)
suspend fun <T> strictSegments(body: suspend () -> T): T {
    StrictBorrows.takeFailures()
    val epoch = StrictBorrows.epoch + 1
    StrictBorrows.epoch = epoch
    StrictBorrows.enabled = true
    var result: Result<T>
    try {
        result = Result.success(body())
    } catch (failure: Throwable) {
        result = Result.failure(failure)
    }
    val leaked = openSegmentsOf(epoch)
    StrictBorrows.enabled = false
    val misuses = StrictBorrows.takeFailures()
    if (misuses.isNotEmpty() || leaked.isNotEmpty()) {
        val error = StrictSegmentsError(misuses, leaked)
        result.exceptionOrNull()?.let { error.addSuppressed(it) }
        throw error
    }
    return result.getOrThrow()
}
