@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.testkit.echo

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.ByteSink
import com.ditchoom.io.WriteResult
import com.ditchoom.io.testkit.echo.EchoWrite
import com.ditchoom.transport.asWriteException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration

/**
 * Writes all of [buffer] within [deadline], and says how far it got when the deadline wins.
 *
 * A stream write may be partial — a QUIC stream takes only what its flow-control credit allows — so
 * one bare `write` whose count is dropped loses the record's tail and leaves the stream misaligned for
 * good. `writeFully` resumes, but its timeout cannot tell "nothing went" from "half went", and an echo
 * probe must: the first leaves the stream intact, the second ends the session ([EchoWrite.Torn]).
 */
public suspend fun ByteSink.writeEcho(
    buffer: ReadBuffer,
    deadline: Duration,
): EchoWrite {
    val total = buffer.remaining()
    var accepted = 0
    var stalled = false
    try {
        withTimeout(deadline) {
            while (buffer.remaining() > 0 && !stalled) {
                val before = buffer.position()
                when (val result = writeAvailable(buffer, deadline)) {
                    is WriteResult.Wrote -> {
                        accepted += result.count
                        val resumeAt = before + result.count
                        if (buffer.position() != resumeAt) buffer.position(resumeAt)
                    }
                    is WriteResult.TimedOut, WriteResult.NothingToWrite -> stalled = true
                    is WriteResult.Ended -> throw result.end.asWriteException(deadline)
                }
            }
        }
    } catch (e: TimeoutCancellationException) {
        // Only this deadline's own cancellation, which wears the same type, is answered here.
        currentCoroutineContext().ensureActive()
        return if (accepted == 0) EchoWrite.TimedOut else EchoWrite.Torn(accepted, total - accepted)
    }
    if (stalled) return if (accepted == 0) EchoWrite.TimedOut else EchoWrite.Torn(accepted, total - accepted)
    return EchoWrite.Written
}
