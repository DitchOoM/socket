package com.ditchoom.file

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.outcome.Outcome
import java.io.IOException
import java.nio.channels.FileChannel

/** How a file is opened that is not only appended to. */
internal sealed interface Opening {
    data object Read : Opening

    class ReadWrite(
        val create: Create,
    ) : Opening
}

/** A file as the platform opened it. */
internal class OpenFile(
    val channel: FileChannel,
    val cache: FileCache = FileCache.None,
)

/** Opens the file at [path] with the platform's own call; it may throw what [toFailure] knows. */
internal expect fun openFile(
    path: FilePath,
    opening: Opening,
): Outcome<OpenFile>

/** Whether an open file has reads that never wait for the drive. */
internal sealed interface FileCache {
    /** It does not: a JDK's channel has none. */
    data object None : FileCache

    class Of(
        val reads: DescriptorReads,
    ) : FileCache
}

/** An open file as a number the system can be asked with. Whoever has it closes it once, with no call under way ([DescriptorReads]). */
internal interface Descriptor {
    /** Reads up to [count] bytes that are in memory at [at] to [address]: how many came, 0 at the end, or the negative `errno`. */
    fun readCached(
        at: Long,
        address: Long,
        count: Int,
    ): Long

    /** The file's size, which the system has in memory for a file that is open. */
    fun size(): Long

    fun close()
}

/** The reads of [descriptor] that never wait. It is let go of when it is closed and no read uses it, whichever comes last. */
internal class DescriptorReads(
    private val descriptor: Descriptor,
) : CachedReads {
    private val uses = Uses()

    override fun read(
        at: Long,
        into: WriteBuffer,
    ): FromCache {
        // Room the system cannot be given an address of is the lane's to fill.
        val memory = into.nativeMemoryAccess ?: return FromCache.Missing
        if (!uses.enter()) return FromCache.Closed
        try {
            val place = into.position()
            var got: Long
            do {
                got = descriptor.readCached(at, memory.nativeAddress + place, into.remaining())
            } while (got == -EINTR)
            return when {
                got > 0 -> {
                    into.position(place + got.toInt())
                    FromCache.got(got.toInt())
                }
                got == 0L -> FromCache.End
                // Kernels before 6 say this of the end of a file too.
                got == -EAGAIN -> if (at >= descriptor.size()) FromCache.End else FromCache.Missing
                got == -EOPNOTSUPP || got == -ENOSYS || got == -EINVAL -> FromCache.Unsupported
                else -> FromCache.Missing
            }
        } finally {
            if (uses.leave()) letGo()
        }
    }

    fun close(): Outcome<Unit> = if (uses.close() == Uses.Close.Now) letGo() else Outcome.Ok

    /** The number is released either way, and nothing was written through it that a failure could be about. */
    private fun letGo(): Outcome<Unit> {
        try {
            descriptor.close()
        } catch (_: IOException) {
            return Outcome.Ok
        }
        return Outcome.Ok
    }

    /** Linux's numbers: only Android has a [Descriptor]. */
    private companion object {
        const val EINTR = 4L
        const val EAGAIN = 11L
        const val EINVAL = 22L
        const val ENOSYS = 38L
        const val EOPNOTSUPP = 95L
    }
}

/**
 * The most a read copies out of the page cache on the caller's thread, which may be an app's main thread: 50 to 75 us on two phones at an app's
 * pace, 1 % of a frame at 120 Hz; twice as much is 100 to 140 (`docs/perf-log.md`). It is also the first chunk of a stream.
 */
internal const val MOST_IN_PLACE = 64 * 1024
