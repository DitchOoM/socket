@file:OptIn(InternalSocketApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.chunk.WriteRoute

/** The [ChunkedSends] of a socket: the bytes it hands over are counted for its observer. */
@InternalSocketApi
class SocketSends(
    route: WriteRoute,
    private val reads: SocketReads,
) : ChunkedSends(route, reads) {
    override fun counted(bytes: ReadBuffer) {
        val counted = reads.tally
        if (counted is LinkTally.On) counted.bytesOut.addAndFetch(bytes.remaining().toLong())
    }
}

/** The scoped sends of a socket that writes through [route]. */
@Suppress("ktlint:standard:function-naming")
@InternalSocketApi
fun ScopedSends(
    route: WriteRoute,
    reads: SocketReads,
): SocketSends = SocketSends(route, reads)
