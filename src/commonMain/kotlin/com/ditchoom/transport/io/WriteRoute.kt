package com.ditchoom.transport.io

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.NowWrite
import kotlin.time.Duration

/** How a link's scoped sends reach it: every call's bytes whole, from any number of callers. */
@InternalIoApi
interface WriteRoute {
    /**
     * Writes all of [bytes] without waiting and answers [Unit], answers the [Throwable] the link's write failed with, or
     * answers a [NowWrite] that took [bytes] and finishes by itself, or [NotNow] with none of them taken.
     */
    fun now(bytes: ReadBuffer): Any = NotNow

    /** Writes all of [bytes] within [deadline]; throws as the link's writes do. */
    suspend fun write(
        bytes: ReadBuffer,
        deadline: Duration,
    )
}
