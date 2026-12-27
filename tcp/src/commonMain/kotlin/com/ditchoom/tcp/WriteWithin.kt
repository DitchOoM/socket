@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.BudgetElapsedCancellation
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.NowWrite
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.StagedPieces
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlin.time.Duration

/** What [writeWithin] answers when the deadline passed and part of the write may be on the wire: the caller ends the link. */
internal const val WRITE_EXPIRED = -1

/** What [writeWithin] answers when the deadline passed before any byte of the write left: the link goes on. */
internal const val WRITE_EXPIRED_UNSENT = -2

/** The expired answer for a write that began with [before] deadline give-ups that left bytes out. */
internal fun PackingWriter.expiredSince(before: Int): Int = if (giveUpsWithBytesOut == before) WRITE_EXPIRED_UNSENT else WRITE_EXPIRED

/**
 * Waits for a write that has begun, at most [deadline]: it is settled before its caller goes on, whatever the bound, so over, taken back, or read
 * from a copy. A bound with nothing left has a way of its own, since a wait of no time need not run its block ([withinDeadline]).
 */
internal suspend inline fun NowWrite.awaitWithin(
    clock: Clock,
    deadline: Duration,
): WithinDeadline<Unit> = if (deadline.isPositive()) withinDeadline(clock, deadline) { await() } else leaveUnlessOver()

/** The bound had passed when this write began: what the link took at once stands, and the caller gives up on the rest as [NowWrite.await] does. */
internal suspend fun NowWrite.leaveUnlessOver(): WithinDeadline<Unit> {
    when (val now = look()) {
        Unit -> return WithinDeadline.Completed(Unit)
        is Throwable -> throw now
    }
    try {
        coroutineScope {
            cancel(BudgetElapsedCancellation())
            await()
        }
    } catch (e: CancellationException) {
        // The bound's own cancel, unless the caller was cancelled too: then that is what it hears.
        if (!currentCoroutineContext().isActive) throw e
    }
    return WithinDeadline.Expired
}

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
            return when (now.awaitWithin(clock, deadline)) {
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
            return when (now.awaitWithin(clock, deadline)) {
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
