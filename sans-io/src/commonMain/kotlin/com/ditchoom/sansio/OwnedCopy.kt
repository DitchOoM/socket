@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk

/**
 * The remaining bytes of [bytes] copied into one buffer of this factory and handed over as [ByteSegments], which free that
 * buffer when closed: how a borrowed body that must outlive the call (a link may still hold it after the call returns)
 * reaches [Outlet.link], which only takes owned bytes. [bytes] do not move. The one copy is the price of borrowing; a
 * caller that hands over its own segments pays none.
 */
@ExperimentalSansIoApi
public fun BufferFactory.ownedCopy(bytes: ReadBuffer): ByteSegments {
    val n = bytes.remaining()
    val copy = allocate(n.bytes)
    copy.write(bytes, bytes.position(), n)
    copy.resetForRead()
    return byteSegmentsOfChunk(copy)
}
