package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.transport.TransportException

/** The seat's [channel], read into buffers from [buffers], by whoever the read state says may read it. */
internal class ChannelChunks(
    private val channel: ChannelRead,
    private val buffers: ChunkSource,
    private val ends: StreamEnds = StreamEnds(),
) {
    /**
     * A ready-to-read [PlatformBuffer], never empty; [NotNow] when the channel has nothing; the [ReadState] it ended in; or
     * [EndUndecided] when the bytes are over and a write call in the operating system says how ([StreamEnds]).
     */
    fun read(): Any {
        val buffer = buffers.take()
        val n =
            try {
                channel.read(buffer)
            } catch (e: TransportException) {
                buffers.giveBack(buffer)
                return ReadState.Failed(e)
            }
        if (n > 0) {
            buffer.resetForRead()
            buffers.got(n)
            return buffer
        }
        buffers.giveBack(buffer)
        if (n == 0) return NotNow
        return when (val end = ends.readMetTheEnd()) {
            is StreamEnd.Known -> readStateOf(end)
            is StreamEnd.NotYet -> EndUndecided
        }
    }
}

/** The bytes are over, and the write call in the operating system decides how they ended: the read is told as it returns. */
internal data object EndUndecided

internal fun readStateOf(end: StreamEnd.Known): ReadState =
    when (end) {
        StreamEnd.Known.PeerFinished -> ReadState.Finished
        is StreamEnd.Known.Lost -> ReadState.Failed(end.cause)
    }
