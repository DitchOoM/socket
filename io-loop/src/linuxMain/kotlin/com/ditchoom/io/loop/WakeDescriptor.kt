@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.io.loop

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.posix.EAGAIN
import platform.posix.close
import platform.posix.errno
import platform.posix.read
import platform.posix.write

/**
 * The eventfd that ends a poller's wait, watched edge-triggered: every write is an event of its own, so the loop never reads it and a wake
 * costs it no call. A write before the wait begins is an event the next wait reports.
 *
 * The count of the writes is kept by the kernel and could one day be full; a write is then refused, no event with it. The waker that meets
 * that takes the count back to nothing and writes again.
 */
internal class WakeDescriptor(
    val fd: Int,
) {
    /** The one that every waker writes, which nothing ever changes; and where a full count is read to, which nobody looks at. */
    private val one = nativeHeap.alloc<ULongVar>().also { it.value = 1uL }
    private val taken = nativeHeap.alloc<ULongVar>()

    /** Any thread, not after [close]. */
    fun wake() {
        while (write(fd, one.ptr, 8.convert()) < 0 && errno == EAGAIN) read(fd, taken.ptr, 8.convert())
    }

    fun close() {
        close(fd)
        nativeHeap.free(one.rawPtr)
        nativeHeap.free(taken.rawPtr)
    }
}
