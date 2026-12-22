@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.MessageContent
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Put

/**
 * Content an app uploads in [pieces], in the order given: each is offered when the connection has room, and the end follows the
 * last. [cancelAfter] pieces and the content stops (it never ends), as an app that is cancelled mid-upload does.
 */
class PiecesContent(
    private val memory: BufferFactory,
    private val pieces: List<ByteArray>,
    private val cancelAfter: Int = pieces.size + 1,
    private val trailers: Fields = Fields.Empty,
) : MessageContent {
    private var next = 0
    private var finished = false

    override fun writeTo(out: ContentOutlet) {
        while (next < pieces.size && next < cancelAfter) {
            val bytes = pieces[next]
            val buffer = memory.allocate(maxOf(1, bytes.size).bytes)
            buffer.writeBytes(bytes, 0, bytes.size)
            buffer.resetForRead()
            val segments = byteSegmentsOfChunk(buffer)
            if (out.piece(segments) != Put.Taken) {
                segments.close()
                return
            }
            next++
        }
        if (next >= pieces.size && !finished && out.finish(trailers) == Put.Taken) finished = true
    }
}
