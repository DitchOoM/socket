@file:OptIn(InternalSocketApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.chunk.WriteRoute

/** The [ChunkedSends] of a socket: the bytes it hands over are counted for its observer. */
@InternalSocketApi
class SocketSends(
    route: WriteRoute,
    private val reads: SocketReads,
    budget: () -> SendBudget,
    memory: () -> BufferFactory,
) : ChunkedSends(route, reads, memory, budget) {
    override fun counted(count: Long) {
        val counted = reads.tally
        if (counted is LinkTally.On) {
            counted.bytesOut.addAndFetch(count)
            counted.writes.addAndFetch(1L)
        }
        reads.wrote(count)
    }
}

/** The scoped sends of a socket that writes through [route]. */
@Suppress("ktlint:standard:function-naming")
@InternalSocketApi
fun ScopedSends(
    route: WriteRoute,
    reads: SocketReads,
    budget: () -> SendBudget = { SendBudget.Default },
    memory: () -> BufferFactory = { BufferFactory.Default },
): SocketSends = SocketSends(route, reads, budget, memory)
