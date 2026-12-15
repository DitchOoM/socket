package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.isPooledChunk
import com.ditchoom.transport.AdaptiveReadSize
import com.ditchoom.transport.ReadBufferSource
import kotlin.concurrent.Volatile

/** Where a seat's reads get their buffers: pooled, sized by what the connection's reads have been ([AdaptiveReadSize]). */
internal fun interface ChunkSource {
    fun take(): PlatformBuffer

    /** A taken buffer the seat is done with (nothing read into it, or the socket closed): back to where it came from. */
    fun giveBack(buffer: PlatformBuffer) = buffer.freeNativeMemory()

    /** A read into a taken buffer got [bytes] (more than 0): what sizes the buffers taken from now on. */
    fun got(bytes: Int) = Unit

    /** The reader: who the buffers taken from now on are read for. */
    fun readFor(whose: Whose) = Unit

    /** [buffer], taken here, as one its caller may keep and free. */
    fun owned(buffer: PlatformBuffer): PlatformBuffer = buffer
}

/** Who has a read's buffer once it is read: the caller ([Callers]), or the library, which lends it ([Librarys]). */
internal enum class Whose { Callers, Librarys }

/**
 * A plain connection's read buffers: with a pool handle for a read whose caller owns them and frees them with
 * `freeNativeMemory()`, and with none, so nothing is allocated, for a scoped read, which only lends them. The loop may
 * read for one kind of read what the other then takes: either kind goes back where it came from, and [owned] copies.
 */
internal class PlainChunks(
    private val source: ReadBufferSource,
    private val sizing: AdaptiveReadSize,
) : ChunkSource {
    @Volatile
    private var whose = Whose.Callers

    override fun take(): PlatformBuffer =
        when (whose) {
            Whose.Callers -> source.acquire(sizing.size)
            Whose.Librarys -> source.takeRaw(sizing.size)
        }

    override fun got(bytes: Int) = sizing.observe(bytes)

    override fun readFor(whose: Whose) {
        if (this.whose != whose) this.whose = whose
    }

    override fun giveBack(buffer: PlatformBuffer) = if (hasHandle(buffer)) buffer.freeNativeMemory() else source.giveBackRaw(buffer)

    override fun owned(buffer: PlatformBuffer): PlatformBuffer {
        if (hasHandle(buffer)) return buffer
        val own = source.acquire(buffer.remaining().bytes)
        own.write(buffer)
        own.resetForRead()
        source.giveBackRaw(buffer)
        return own
    }

    @OptIn(InternalBufferApi::class) // the wrapper-count test cannot tell a handle from a pooled run, which is itself a wrapper
    private fun hasHandle(buffer: PlatformBuffer): Boolean = buffer.isPooledChunk()
}

/** Read buffers with no handle, for a seat whose reads never leave the library: each goes back to [source] exactly once. */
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
