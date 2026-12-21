@file:OptIn(InternalSocketApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.chunk.WriteRoute
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** The [ChunkedSends] of a socket: the bytes it hands over are counted for its observer. */
@InternalSocketApi
class SocketSends(
    route: WriteRoute,
    private val reads: SocketReads,
    budget: () -> SendBudget,
    memory: () -> BufferFactory,
    worker: CoroutineDispatcher,
) : ChunkedSends(route, reads, memory, budget, worker) {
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
    /** Where a value too large for a run is encoded: a simulation's dispatcher, so its time does not pass while a real thread works. */
    worker: CoroutineDispatcher = Dispatchers.Default,
    memory: () -> BufferFactory = { BufferFactory.Default },
): SocketSends = SocketSends(route, reads, budget, memory, worker)
