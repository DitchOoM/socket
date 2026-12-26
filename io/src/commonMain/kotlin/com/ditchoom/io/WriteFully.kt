package com.ditchoom.io

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.Outcome
import kotlin.time.Duration

/**
 * Writes every byte of [buffer], resuming after each partial write until it is drained. A short write is corruption for
 * a length-prefixed protocol, so a framed writer calls this and never [ByteSink.write] alone.
 *
 * Resumption follows the reported count, not the cursor, so it works for a sink that moves the cursor and one that
 * leaves it. Answers the bytes written, `DeadlinePassed` when the sink took nothing within [deadline], or the end the
 * stream reached.
 */
suspend fun ByteSink.writeFully(
    buffer: ReadBuffer,
    deadline: Duration,
): Outcome<BytesWritten> {
    val written = drained(buffer, deadline)
    afterMessage()
    return written
}

/** [writeFully] for a part of a message: inlined, so that neither has a continuation more. */
internal suspend inline fun ByteSink.drained(
    buffer: ReadBuffer,
    deadline: Duration,
): Outcome<BytesWritten> {
    var total = 0
    while (buffer.remaining() > 0) {
        val before = buffer.position()
        when (val result = writeAvailable(buffer, deadline)) {
            is WriteResult.Wrote -> {
                total += result.count
                val resumeAt = before + result.count
                if (buffer.position() != resumeAt) buffer.position(resumeAt)
            }
            is WriteResult.TimedOut, WriteResult.NothingToWrite -> return Outcome.failed(DeadlinePassed(total.toLong()))
            is WriteResult.Ended -> return Outcome.failed(result.end)
        }
    }
    return Outcome.ok(BytesWritten(total))
}

/** [writeFully] within the sink's [ByteSink.writePolicy], which bounds each underlying call, not the loop. */
suspend fun ByteSink.writeFully(buffer: ReadBuffer): Outcome<BytesWritten> = writeFully(buffer, writePolicy.toDuration())
