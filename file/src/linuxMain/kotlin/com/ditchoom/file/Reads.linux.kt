@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.file.native.ditchoom_file_read_cached
import com.ditchoom.outcome.Outcome
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toCPointer
import platform.posix.EINVAL
import platform.posix.ENOSYS
import platform.posix.EOPNOTSUPP

internal actual fun readsOf(handle: PosixHandle): Reads = cachedFirst(handle, KernelCall.Kernel)

/** The reads of [handle] that take what is in memory first, asking the kernel through [call]. */
internal fun cachedFirst(
    handle: PosixHandle,
    call: KernelCall,
): Reads = CacheFirst(KernelCache(handle, call), RingReads(handle, LaneReads(handle), ProcessRing), MOST_IN_PLACE)

/**
 * The one call that reads what the page cache holds, `preadv2` with no waiting: what it said, which is a count, **0 when it has nothing to
 * give, which is not the end of the file** (readv(2) BUGS: Linux 5.9 and 5.10 answer 0 there although the file goes on), or the negative
 * `errno`.
 */
internal fun interface KernelCall {
    fun read(
        fd: Int,
        address: Long,
        room: Int,
        at: Long,
    ): Long

    companion object {
        val Kernel = KernelCall { fd, address, room, at -> ditchoom_file_read_cached(fd, address.toCPointer<ByteVar>(), room.toLong(), at) }
    }
}

/** The most a read copies out of the page cache on the caller's thread. */
private const val MOST_IN_PLACE = 1024 * 1024

/** What the kernel holds in memory of the file [handle] has open. */
internal class KernelCache(
    private val handle: PosixHandle,
    private val call: KernelCall = KernelCall.Kernel,
) : CachedReads {
    override fun read(
        at: Long,
        into: WriteBuffer,
    ): FromCache =
        handle
            .use { fd ->
                val got =
                    answerOf(into) { address, room -> call.read(fd, address, room, at) }
                Outcome.ok(answered(got))
            }.fold({ it }, { FromCache.Closed })

    private fun answered(got: Long): FromCache =
        when {
            got > 0 -> FromCache.got(got.toInt())
            // Not the end: only a read that waits, on the lane or the ring, can say that.
            got == 0L -> FromCache.NoBytes
            // Old kernels and some volumes have no such call.
            else ->
                when (-got.toInt()) {
                    EOPNOTSUPP, ENOSYS, EINVAL -> FromCache.Unsupported
                    else -> FromCache.Missing
                }
        }
}
