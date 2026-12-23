package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.tcp.AdaptiveReadSize
import com.ditchoom.tcp.ReadBufferSource

/** Where a seat's reads get their buffers: pooled, sized by what the connection's reads have been ([AdaptiveReadSize]). */
internal fun interface ChunkSource {
    fun take(): PlatformBuffer

    /** A taken buffer the seat is done with (nothing read into it, or the socket closed): back to where it came from. */
    fun giveBack(buffer: PlatformBuffer) = buffer.freeNativeMemory()

    /** A read into a taken buffer got [bytes] (more than 0): what sizes the buffers taken from now on. */
    fun got(bytes: Int) = Unit

    /** [buffer], taken here, as one its caller may keep and free. */
    fun owned(buffer: PlatformBuffer): PlatformBuffer = buffer
}

/**
 * Read buffers with no pool handle, so nothing is allocated for a read: the library lends them to a read's block, and each goes
 * back to [source] exactly once. One a caller keeps is a pooled copy ([owned]).
 */
internal class RawChunks(
    private val source: ReadBufferSource,
    private val sizing: AdaptiveReadSize,
) : ChunkSource {
    override fun take(): PlatformBuffer = source.takeRaw(sizing.size)

    override fun got(bytes: Int) = sizing.observe(bytes)

    override fun giveBack(buffer: PlatformBuffer) = source.giveBackRaw(buffer)

    // A raw buffer goes back raw, so one a caller keeps is a pooled copy (the default, the buffer itself, would be freed
    // as if it were pooled).
    override fun owned(buffer: PlatformBuffer): PlatformBuffer {
        val own = source.acquire(buffer.remaining().bytes)
        own.write(buffer)
        own.resetForRead()
        source.giveBackRaw(buffer)
        return own
    }
}
