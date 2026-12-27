@file:OptIn(com.ditchoom.io.InternalIoApi::class, EngineApi::class)

package com.ditchoom.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Lent
import com.ditchoom.io.chunk.Leases
import com.ditchoom.sansio.EngineApi

/**
 * Lends the bytes a JavaScript `Uint8Array` delivered ([this], the one copy of the browser boundary) to [block], then frees
 * them: the block's [Lent] is valid only while it runs, as every read's is.
 */
internal inline fun <R> ReadBuffer.lentTo(block: Lent.() -> R): R {
    val lease = Leases.lend(this, Leases.stripe())
    try {
        return Lent(lease).block()
    } finally {
        Leases.end(lease)
        freeIfNeeded()
    }
}
