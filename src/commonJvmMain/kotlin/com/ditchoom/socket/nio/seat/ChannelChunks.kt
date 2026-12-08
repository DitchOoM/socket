package com.ditchoom.socket.nio.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.socket.io.NotNow
import com.ditchoom.socket.nio.jvmBytes
import com.ditchoom.socket.wrapJvmException
import java.io.IOException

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
                channel.read(buffer.jvmBytes)
            } catch (e: IOException) {
                buffers.giveBack(buffer)
                return ReadState.Failed(wrapJvmException(e))
            }
        if (n > 0) {
            buffer.resetForRead()
            return buffer
        }
        buffers.giveBack(buffer)
        return if (n < 0) ReadState.Finished else NotNow
    }
}
