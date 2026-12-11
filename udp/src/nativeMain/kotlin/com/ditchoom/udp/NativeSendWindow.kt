@file:OptIn(ExperimentalForeignApi::class, RawPoolApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.RawPoolApi
import com.ditchoom.buffer.pool.ThreadingMode
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toCPointer

/** Native memory a send reads from when the caller's buffer has none of its own; taken and returned on any thread. */
internal object NativeSendStaging {
    private const val MAX_POOLED = 16
    private const val LARGEST_DATAGRAM = 65_535

    private val pool =
        BufferPool(
            threadingMode = ThreadingMode.MultiThreaded,
            maxPoolSize = MAX_POOLED,
            defaultBufferSize = LARGEST_DATAGRAM.bytes,
            factory = BufferFactory.deterministic(),
        )

    /** A read-ready native copy of [source]'s remaining bytes; [source]'s position is unchanged. Back with [giveBack], once. */
    fun copyOf(
        source: ReadBuffer,
        length: Int,
    ): PlatformBuffer {
        val start = source.position()
        val staged = pool.acquireRaw((maxOf(length, 1)).bytes)
        staged.write(source)
        source.position(start)
        staged.resetForRead()
        return staged
    }

    fun giveBack(staged: PlatformBuffer) = pool.releaseRaw(staged)
}

/**
 * Runs [send] with the address of this buffer's readable window, `[position, limit)`, in native memory.
 *
 * A buffer with native memory is sent from where it is: no copy, no allocation. One without (a GC-heap buffer,
 * which is what `BufferFactory.Default` gives on Linux) is copied into a pooled native buffer first. Either way
 * this buffer's position is where it was afterwards, and the staging buffer goes back to the pool when [send]
 * ends, however it ends: [send] is the whole life of the kernel's read, so a send that completes, fails or is
 * cancelled has nothing still reading the staged bytes when it returns or throws. A send that hands the bytes on
 * to something that reads them later (and does not wait for it) must not use this.
 */
internal inline fun <R> ReadBuffer.withNativeWindow(send: (CPointer<ByteVar>) -> R): R {
    val length = remaining()
    val access = nativeMemoryAccess
    if (access != null && length > 0) return send((access.nativeAddress + position()).toCPointer<ByteVar>()!!)
    val staged = NativeSendStaging.copyOf(this, length)
    try {
        return send(staged.nativeMemoryAccess!!.nativeAddress.toCPointer<ByteVar>()!!)
    } finally {
        NativeSendStaging.giveBack(staged)
    }
}
