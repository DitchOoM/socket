package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.io.InternalIoApi

/**
 * This factory, which a connection or a file may use: their buffers are taken on one thread and given back on another, and a pool made for
 * one thread ([ThreadingMode.SingleThreaded], which `BufferPool()` is unless it is told otherwise) then lends one buffer to two owners,
 * each writing over the other's bytes. Such a pool is refused here, where it is handed over, and not noticed as a broken protocol later.
 */
@InternalIoApi
fun BufferFactory.forManyThreads(): BufferFactory {
    if (this is BufferPool && threadingMode != ThreadingMode.MultiThreaded) throw PoolForOneThread()
    return this
}

/** A mistake in the program that no later moment can make good: a pool for one thread was given to something that several threads use. */
internal class PoolForOneThread : IllegalArgumentException() {
    override val message: String
        get() =
            "this BufferPool is for one thread, and buffers of a connection or a file are taken and given back on several: " +
                "make it with BufferPool(threadingMode = ThreadingMode.MultiThreaded, ...)"
}
