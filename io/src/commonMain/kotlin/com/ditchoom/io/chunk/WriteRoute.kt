package com.ditchoom.io.chunk

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import kotlin.time.Duration

/** How a link's scoped sends reach it: every call's bytes whole, from any number of callers. */
@InternalIoApi
interface WriteRoute {
    /**
     * Writes all of [bytes] without waiting and answers [Unit], answers the [Throwable] the link's write failed with, or
     * answers a [NowWrite] that took [bytes] and finishes by itself, or [NotNow] with none of them taken.
     */
    fun now(bytes: ReadBuffer): Any = NotNow

    /**
     * [now] for a group: all of [buffers] (two or more), in order, in ONE operating-system call where the link can make one.
     * [NotNow], with nothing taken, for a link that cannot do it without waiting.
     */
    fun nowGroup(buffers: List<ReadBuffer>): Any = NotNow

    /**
     * Writes all of [buffers], in order, within [deadline], in one gather where the link can make one. The default writes
     * them one after another, which leaves a gap another caller's write may fall into: a link with a gather overrides it.
     */
    suspend fun writeGroup(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ) {
        for (i in 0 until buffers.size) write(buffers[i], deadline)
    }

    /** Writes all of [bytes] within [deadline]; throws as the link's writes do. */
    suspend fun write(
        bytes: ReadBuffer,
        deadline: Duration,
    )
}
