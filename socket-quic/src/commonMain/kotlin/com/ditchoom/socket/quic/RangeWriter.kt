package com.ditchoom.socket.quic

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer

/**
 * A [WriteBuffer] that copies a range of another buffer's bytes in at its position, without moving that buffer or making
 * a view of it. A stream's value writer is one, so an encoder that writes part of a buffer it does not own (an HTTP/3
 * DATA frame's body, say) costs no object per write.
 */
@InternalQuicApi
interface RangeWriter : WriteBuffer {
    /** Writes the [length] bytes of [source] from its index [from] at the position, and moves past them; [source] is not moved. */
    fun writeRange(
        source: ReadBuffer,
        from: Int,
        length: Int,
    )
}
