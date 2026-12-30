package com.ditchoom.io.chunk

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Portion
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.time.Duration

/**
 * How a link's scoped sends reach it: every call's bytes whole, from any number of callers.
 *
 * **The position of what is lent.** A write that went need not move it: the caller of the route ([com.ditchoom.io.ChunkedSends]) puts it at
 * the limit, for every route. A write that throws or answers a [Throwable] leaves it where the bytes the link did not take begin, or before
 * that place, never behind it, so that no byte in front of the position is unsent; a link that took none leaves it where it was. The limit
 * and the bytes themselves are as they were, whatever the answer.
 */
@InternalIoApi
interface WriteRoute {
    /** What this link's bounds are counted on: the clock of its config, also for the waits in front of a write ([PendingRuns]). */
    @OptIn(ExperimentalSansIoApi::class)
    val clock: Clock

    /**
     * Writes all of [bytes] without waiting and answers [Unit], answers the [Throwable] the link's write failed with, or
     * answers a [NowWrite] that took [bytes] and finishes by itself, or [NotNow] with none of them taken.
     */
    fun now(bytes: ReadBuffer): Any = NotNow

    /**
     * Writes all of [bytes] and has finished when it answers [Unit], or answers [NotNow] with none of them taken: a write with a deadline may
     * go this way, because nothing of it is still under way that the deadline would have to end.
     */
    fun atOnce(bytes: ReadBuffer): Any = NotNow

    /**
     * [now] for a group: all of [buffers] (two or more), in order, in ONE operating-system call where the link can make one.
     * [NotNow], with nothing taken, for a link that cannot do it without waiting.
     */
    fun nowGroup(buffers: List<ReadBuffer>): Any = NotNow

    /**
     * [now] for the runs a flush writes: one buffer as [now], two or more as [nowGroup]. A link whose plain sends must not
     * change may take the runs without [now] taking them.
     */
    fun nowRuns(buffers: List<ReadBuffer>): Any = if (buffers.size == 1) now(buffers[0]) else nowGroup(buffers)

    /**
     * Writes all of [buffers], in order, within [deadline], in one gather where the link can make one. They are one message: no other write's
     * bytes and no finish come between them, and none is left half sent for a clean end to follow.
     */
    suspend fun writeGroup(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    )

    /**
     * Writes all of [portion], which [nowRuns] did not take, for as long as the peer takes. A link that has waits between its reads of the
     * memory makes each read a step of [portion]'s, so that the memory can be taken back in between. One that says nothing here writes a copy.
     */
    @OptIn(EngineApi::class)
    suspend fun writePortion(portion: Portion) {
        portion.letGo()
        val own = portion.segments
        if (own.size == 1) write(own[0], Duration.INFINITE) else writeGroup(own, Duration.INFINITE)
    }

    /** Writes all of [bytes] within [deadline]; throws as the link's writes do. */
    suspend fun write(
        bytes: ReadBuffer,
        deadline: Duration,
    )
}
