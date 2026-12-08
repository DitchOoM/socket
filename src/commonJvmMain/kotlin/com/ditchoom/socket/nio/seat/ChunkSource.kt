package com.ditchoom.socket.nio.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.socket.ReadBufferSource

/** Where a seat's reads get their buffers: pooled, sized once for the connection. */
internal fun interface ChunkSource {
    fun take(): PlatformBuffer

    /** A taken buffer the seat is done with (nothing read into it, or the socket closed): back to where it came from. */
    fun giveBack(buffer: PlatformBuffer) = buffer.freeNativeMemory()
}

/** Read buffers with a pool handle: a read hands them to its caller, who frees them with `freeNativeMemory()`. */
internal class HandleChunks(
    private val source: ReadBufferSource,
    private val size: Int,
) : ChunkSource {
    override fun take(): PlatformBuffer = source.acquire(size)
}

/** Read buffers with no handle, for a seat whose reads never leave the library: each goes back to [source] exactly once. */
internal class RawChunks(
    private val source: ReadBufferSource,
    private val size: Int,
) : ChunkSource {
    override fun take(): PlatformBuffer = source.takeRaw(size)

    override fun giveBack(buffer: PlatformBuffer) = source.giveBackRaw(buffer)
}
