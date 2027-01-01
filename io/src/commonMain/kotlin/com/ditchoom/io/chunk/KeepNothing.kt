package com.ditchoom.io.chunk

import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.InternalIoApi

/**
 * Gives every idle buffer of this pool back to its factory, for a pool whose owner ended. [BufferPool.trim] frees as much as it counted when
 * it began, and that count is short while another thread empties the same pool (its walk follows a buffer that was just taken), so after one
 * call buffers may stay, and a pool nobody uses again keeps them for good. This asks until the pool is empty: whoever gives the last buffer
 * back and calls this finds it. Only for a pool that gets a bounded number of buffers back from now on.
 *
 * The process's pool ([BufferPool.io]) has no end and is in use by others, so it is trimmed once: it would never be found empty.
 */
@InternalIoApi
fun BufferPool.keepNothing() {
    trim()
    if (this === BufferPool.io) return
    while (stats().currentPoolSize > 0) trim()
}
