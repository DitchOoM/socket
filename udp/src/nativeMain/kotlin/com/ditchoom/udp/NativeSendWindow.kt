@file:OptIn(ExperimentalForeignApi::class, RawPoolApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.RawPoolApi
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.withNativeAddress
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toCPointer

/**
 * Native memory a send reads from when the caller's buffer is not one contiguous window [withNativeAddress] can hand
 * out without a copy (a composite buffer, or an empty window); taken and returned on any thread. [withNativeAddress]
 * would stage these too, but into a fresh native allocation per send; this is the pool, which allocates nothing.
 */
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

    /** A read-ready native copy of [source]'s remaining bytes (one scratch byte if none); [source]'s position is unchanged. Back with [giveBack], once. */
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
 * A buffer with native memory, or a backing array (pinned for the call), is sent from where it is ([withNativeAddress]):
 * no copy, no allocation. Any other (a composite) is copied into a pooled native buffer first, because
 * [withNativeAddress] would stage it into a fresh allocation per send. Either way this buffer's position is where it was
 * afterwards, and the staging buffer goes back to the pool when [send] ends, however it ends: [send] is the whole life of
 * the kernel's read, so a send that completes, fails or is cancelled has nothing still reading the staged bytes when it
 * returns or throws. A send that hands the bytes on to something that reads them later (and does not wait for it) must
 * not use this.
 *
 * An empty window is always staged (one scratch byte, so there is an address): buffer's `withNativeAddress` of an empty
 * window at the end of a GC-heap array pins index `size` of the array, which is out of range, and throws. Remove this
 * branch when buffer fixes that (buffer #455).
 */
internal inline fun <R> ReadBuffer.withNativeWindow(send: (CPointer<ByteVar>) -> R): R {
    val length = remaining()
    if (length > 0 && (nativeMemoryAccess != null || managedMemoryAccess != null)) {
        return withNativeAddress { address, _ -> send(address.toCPointer<ByteVar>()!!) }
    }
    val staged = NativeSendStaging.copyOf(this, length)
    try {
        return send(staged.nativeMemoryAccess!!.nativeAddress.toCPointer<ByteVar>()!!)
    } finally {
        NativeSendStaging.giveBack(staged)
    }
}
