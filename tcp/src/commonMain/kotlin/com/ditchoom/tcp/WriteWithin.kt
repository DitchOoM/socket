@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.NowWrite
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.StagedPieces
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.time.Duration

/** What [writeWithin] answers when the deadline passed and part of the write may be on the wire: the caller ends the link. */
internal const val WRITE_EXPIRED = -1

/** What [writeWithin] answers when the deadline passed before any byte of the write left: the link goes on. */
internal const val WRITE_EXPIRED_UNSENT = -2

/** The expired answer for a write that began with [before] deadline give-ups that left bytes out. */
internal fun PackingWriter.expiredSince(before: Int): Int = if (giveUpsWithBytesOut == before) WRITE_EXPIRED_UNSENT else WRITE_EXPIRED

/**
 * Writes all of [buffer]'s remaining bytes through this writer within [deadline] and answers how many, or [WRITE_EXPIRED]
 * when the deadline passed first with part of it out (the caller ends the link), or [WRITE_EXPIRED_UNSENT] when none of it left
 * (the link goes on). The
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
    clock: Clock,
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
            val before = giveUpsWithBytesOut
            return when (withinDeadline(clock, deadline) { now.await() }) {
                is WithinDeadline.Completed -> total
                WithinDeadline.Expired -> expiredSince(before)
            }
        }
    }
    if (deadline.isInfinite()) return write(buffer)
    val before = giveUpsWithBytesOut
    return when (val waited = withinDeadline(clock, deadline) { write(buffer) }) {
        is WithinDeadline.Completed -> waited.value
        WithinDeadline.Expired -> expiredSince(before)
    }
}

/**
 * [PackingWriter.writeGroup] within [deadline]: how many bytes, or [WRITE_EXPIRED] / [WRITE_EXPIRED_UNSENT] when the deadline passed
 * first (as for [writeWithin]). Every buffer is written whole, in order, in one gather where the link can.
 *
 * Inline and first through [PackingWriter.writeGroupNow], as [writeWithin] is through [PackingWriter.writeNow]: a free
 * link takes the group with no suspension and no allocation.
 */
internal suspend inline fun PackingWriter.writeGroupWithin(
    buffers: List<ReadBuffer>,
    deadline: Duration,
    clock: Clock,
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
            val before = giveUpsWithBytesOut
            return when (withinDeadline(clock, deadline) { now.await() }) {
                is WithinDeadline.Completed -> total
                WithinDeadline.Expired -> expiredSince(before)
            }
        }
    }
    if (deadline.isInfinite()) return writeGroup(buffers)
    val before = giveUpsWithBytesOut
    return when (val waited = withinDeadline(clock, deadline) { writeGroup(buffers) }) {
        is WithinDeadline.Completed -> waited.value
        WithinDeadline.Expired -> expiredSince(before)
    }
}

/**
 * [PackingWriter.writeStaged] within [deadline], for buffers of which the link cannot take some where they lie; it copies those, so it has
 * no way to take them at once. Answers as [writeGroupWithin].
 */
internal suspend fun PackingWriter.writeStagedWithin(
    buffers: List<ReadBuffer>,
    pieces: StagedPieces,
    deadline: Duration,
    clock: Clock,
): Int {
    if (deadline.isInfinite()) return writeStaged(buffers, pieces)
    val before = giveUpsWithBytesOut
    return when (val waited = withinDeadline(clock, deadline) { writeStaged(buffers, pieces) }) {
        is WithinDeadline.Completed -> waited.value
        WithinDeadline.Expired -> expiredSince(before)
    }
}

/** Moves each buffer past the bytes of it a gather wrote whole: for a sink that leaves positions to the caller. */
internal fun List<ReadBuffer>.movedPastWritten() {
    for (buffer in this) buffer.position(buffer.limit())
}
