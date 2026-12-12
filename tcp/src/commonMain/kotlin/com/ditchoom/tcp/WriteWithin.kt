package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.NowWrite
import com.ditchoom.io.chunk.PackingWriter
import kotlin.time.Duration

/** What [writeWithin] answers when the deadline passed before the bytes were written. */
internal const val WRITE_EXPIRED = -1

/**
 * Writes all of [buffer]'s remaining bytes through this writer within [deadline] and answers how many, or [WRITE_EXPIRED]
 * when the deadline passed first (the caller ends the link, as a bounded write that blows its deadline always does). The
 * buffer's position is the sink's: the caller moves it on success.
 *
 * Inline, so the answer at once costs the caller no frame (a Kotlin/Native continuation object) of its own. A link that
 * takes the bytes at once (a send that took them all, or a copy of them) answers with no suspension, no deadline armed and
 * no allocation: [PackingWriter.writeNow]. Only a write that must wait (a full send buffer, a link another write holds)
 * waits, and only then under [deadline] (an infinite one waits with nothing armed).
 */
internal suspend inline fun PackingWriter.writeWithin(
    buffer: ReadBuffer,
    deadline: Duration,
): Int {
    val total = buffer.remaining()
    when (val now = if (total == 0) NotNow else writeNow(buffer)) {
        Unit -> return total
        is Throwable -> throw now
        is NowWrite -> {
            if (deadline.isInfinite()) {
                now.await()
                return total
            }
            return when (withinDeadline(deadline) { now.await() }) {
                is WithinDeadline.Completed -> total
                WithinDeadline.Expired -> WRITE_EXPIRED
            }
        }
    }
    if (deadline.isInfinite()) return write(buffer)
    return when (val waited = withinDeadline(deadline) { write(buffer) }) {
        is WithinDeadline.Completed -> waited.value
        WithinDeadline.Expired -> WRITE_EXPIRED
    }
}

/**
 * [PackingWriter.writeGroup] within [deadline]: how many bytes, or [WRITE_EXPIRED] when the deadline passed first (the
 * caller ends the link, as for [writeWithin]). Every buffer is written whole, in order, in one gather where the link can.
 *
 * Inline and first through [PackingWriter.writeGroupNow], as [writeWithin] is through [PackingWriter.writeNow]: a free
 * link takes the group with no suspension and no allocation.
 */
internal suspend inline fun PackingWriter.writeGroupWithin(
    buffers: List<ReadBuffer>,
    deadline: Duration,
): Int {
    var total = 0
    for (i in 0 until buffers.size) total += buffers[i].remaining()
    when (val now = writeGroupNow(buffers)) {
        Unit -> return total
        is Throwable -> throw now
        is NowWrite -> {
            if (deadline.isInfinite()) {
                now.await()
                return total
            }
            return when (withinDeadline(deadline) { now.await() }) {
                is WithinDeadline.Completed -> total
                WithinDeadline.Expired -> WRITE_EXPIRED
            }
        }
    }
    if (deadline.isInfinite()) return writeGroup(buffers)
    return when (val waited = withinDeadline(deadline) { writeGroup(buffers) }) {
        is WithinDeadline.Completed -> waited.value
        WithinDeadline.Expired -> WRITE_EXPIRED
    }
}

/** Moves each buffer past the bytes of it a gather wrote whole: for a sink that leaves positions to the caller. */
internal fun List<ReadBuffer>.movedPastWritten() {
    for (buffer in this) buffer.position(buffer.limit())
}
