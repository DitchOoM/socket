@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.BudgetElapsedCancellation
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.NowWrite
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.StagedPieces
import com.ditchoom.io.chunk.Went
import com.ditchoom.io.chunk.WhatWent
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlin.jvm.JvmInline
import kotlin.time.Duration

/** What a bounded write came to: whole, or its bound passed with [Went.Part] or [Went.Nothing] of it out. A number, so an answer at once allocates nothing. */
@JvmInline
internal value class Written private constructor(
    /** The bytes of a write that went whole; else the complement of those that left. */
    private val raw: Int,
) {
    /**
     * How many bytes, all of the write. Else its bound passed, and [passed] is given how many of them had left: with some the caller ends the link, since
     * nothing can follow a part; with 0 the link goes on.
     */
    inline fun orPassed(passed: (left: Int) -> Nothing): Int = if (isWhole) count else passed(left)

    internal val isWhole: Boolean get() = raw >= 0

    internal val count: Int get() = raw

    internal val left: Int get() = raw.inv()

    override fun toString(): String = if (isWhole) "Whole($raw)" else "Passed(left=$left)"

    companion object {
        fun whole(count: Int) = Written(count)

        fun passed(left: Int) = Written(left.inv())

        /** Nothing of it left. */
        val Nothing = passed(0)
    }
}

/** What a write of [total] bytes whose bound passed came to: one that was whole on the wire by then is no timeout, and its caller must not send it again. */
internal fun WhatWent.of(total: Int): Written =
    when (val went = went()) {
        Went.Nothing -> Written.Nothing
        is Went.Part -> Written.passed(went.bytes.toInt())
        Went.Whole -> Written.whole(total)
    }

/**
 * Waits for a write that has begun, at most [deadline]: it is settled before its caller goes on, whatever the bound, so over, taken back, or read
 * from a copy. A bound with nothing left has a way of its own, since a wait of no time need not run its block ([withinDeadline]).
 */
internal suspend inline fun NowWrite.awaitWithin(
    clock: Clock,
    deadline: Duration,
    asks: WhatWent,
): WithinDeadline<Unit> = if (deadline.isPositive()) withinDeadline(clock, deadline) { await(asks) } else leaveUnlessOver(asks)

/** The bound had passed when this write began: what the link took at once stands, and the caller gives up on the rest as [NowWrite.await] does. */
internal suspend fun NowWrite.leaveUnlessOver(asks: WhatWent): WithinDeadline<Unit> {
    when (val now = look()) {
        Unit -> return WithinDeadline.Completed(Unit)
        is Throwable -> throw now
    }
    try {
        coroutineScope {
            cancel(BudgetElapsedCancellation())
            await(asks)
        }
    } catch (e: CancellationException) {
        // The bound's own cancel, unless the caller was cancelled too: then that is what it hears.
        if (!currentCoroutineContext().isActive) throw e
    }
    return WithinDeadline.Expired
}

/**
 * Writes all of [buffer]'s remaining bytes through this writer within [deadline] and answers how many, or how much of it had left when the
 * deadline passed first ([Written]). The buffer's position is the sink's: the caller moves it on success.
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
): Written {
    val total = buffer.remaining()
    when (val now = if (total == 0) NotNow else writeNow(buffer)) {
        Unit -> return Written.whole(total)
        is Throwable -> throw now
        is NowWrite -> {
            if (deadline.isInfinite()) {
                now.await()
                return Written.whole(total)
            }
            val asks = WhatWent()
            return when (now.awaitWithin(clock, deadline, asks)) {
                is WithinDeadline.Completed -> Written.whole(total)
                WithinDeadline.Expired -> asks.of(total)
            }
        }
    }
    if (deadline.isInfinite()) return Written.whole(write(buffer))
    val asks = WhatWent()
    return when (val waited = withinDeadline(clock, deadline) { write(buffer, asks) }) {
        is WithinDeadline.Completed -> Written.whole(waited.value)
        WithinDeadline.Expired -> asks.of(total)
    }
}

/**
 * [PackingWriter.writeGroup] within [deadline]: how many bytes, or how much had left when the deadline passed
 * first (as for [writeWithin]). Every buffer is written whole, in order, in one gather where the link can.
 *
 * Inline and first through [PackingWriter.writeGroupNow], as [writeWithin] is through [PackingWriter.writeNow]: a free
 * link takes the group with no suspension and no allocation.
 */
internal suspend inline fun PackingWriter.writeGroupWithin(
    buffers: List<ReadBuffer>,
    deadline: Duration,
    clock: Clock,
): Written {
    var total = 0
    for (i in 0 until buffers.size) total += buffers[i].remaining()
    when (val now = writeGroupNow(buffers)) {
        Unit -> return Written.whole(total)
        is Throwable -> throw now
        is NowWrite -> {
            if (deadline.isInfinite()) {
                now.await()
                return Written.whole(total)
            }
            val asks = WhatWent()
            return when (now.awaitWithin(clock, deadline, asks)) {
                is WithinDeadline.Completed -> Written.whole(total)
                WithinDeadline.Expired -> asks.of(total)
            }
        }
    }
    if (deadline.isInfinite()) return Written.whole(writeGroup(buffers))
    val asks = WhatWent()
    return when (val waited = withinDeadline(clock, deadline) { writeGroup(buffers, asks) }) {
        is WithinDeadline.Completed -> Written.whole(waited.value)
        WithinDeadline.Expired -> asks.of(total)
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
): Written {
    if (deadline.isInfinite()) return Written.whole(writeStaged(buffers, pieces))
    var total = 0
    for (i in 0 until buffers.size) total += buffers[i].remaining()
    val asks = WhatWent()
    return when (val waited = withinDeadline(clock, deadline) { writeStaged(buffers, pieces, asks) }) {
        is WithinDeadline.Completed -> Written.whole(waited.value)
        WithinDeadline.Expired -> asks.of(total)
    }
}

/** What a message ends with whose step threw this: a bound that passed counts the [before] bytes of the steps that went whole ahead of it. */
internal fun Throwable.afterSending(before: Long): Throwable {
    if (this !is TransportException) return this
    val passed = failure
    if (before == 0L || passed !is TransportFailure.Timeout.Write) return this
    return TransportException(TransportFailure.Timeout.Write(passed.deadline, passed.localStall, before + passed.bytesTaken), this)
}

/** Moves each buffer past the bytes of it a gather wrote whole: for a sink that leaves positions to the caller. */
internal fun List<ReadBuffer>.movedPastWritten() {
    for (buffer in this) buffer.position(buffer.limit())
}
