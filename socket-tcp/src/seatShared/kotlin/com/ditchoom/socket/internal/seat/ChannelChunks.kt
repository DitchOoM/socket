package com.ditchoom.socket.internal.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.socket.PlatformIOException
import com.ditchoom.socket.internal.io.NotNow

/** The seat's [channel], read into buffers from [buffers], by whoever the read state says may read it. */
internal class ChannelChunks(
    private val channel: ChannelRead,
    private val buffers: ChunkSource,
) {
    /** A ready-to-read [PlatformBuffer], never empty; [NotNow] when the channel has nothing; or the [ReadState] it ended in. */
    fun read(): Any {
        val buffer = buffers.take()
        val n =
            try {
                channel.read(buffer)
            } catch (e: PlatformIOException) {
                buffers.giveBack(buffer)
                return ReadState.Failed(e)
            }
        if (n > 0) {
            buffer.resetForRead()
            return buffer
        }
        buffers.giveBack(buffer)
        return if (n < 0) ReadState.Finished else NotNow
    }
}
