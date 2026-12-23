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

internal actual fun readsOf(handle: PosixHandle): Reads =
    CacheFirst(KernelCache(handle), RingReads(handle, LaneReads(handle), ProcessRing), MOST_IN_PLACE)

/** The most a read copies out of the page cache on the caller's thread. */
private const val MOST_IN_PLACE = 1024 * 1024

/** What the kernel holds in memory of the file [handle] has open. */
internal class KernelCache(
    private val handle: PosixHandle,
) : CachedReads {
    override fun read(
        at: Long,
        into: WriteBuffer,
    ): FromCache =
        handle
            .use { fd ->
                val got = answerOf(into) { address, room -> ditchoom_file_read_cached(fd, address.toCPointer<ByteVar>(), room.toLong(), at) }
                Outcome.ok(
                    when {
                        got > 0 -> FromCache.got(got.toInt())
                        got == 0L -> FromCache.End
                        // Old kernels and some volumes have no such call.
                        else ->
                            when (-got.toInt()) {
                                EOPNOTSUPP, ENOSYS, EINVAL -> FromCache.Unsupported
                                else -> FromCache.Missing
                            }
                    },
                )
            }.fold({ it }, { FromCache.Closed })
}
