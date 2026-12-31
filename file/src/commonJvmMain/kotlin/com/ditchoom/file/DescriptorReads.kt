package com.ditchoom.file

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Failure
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

/**
 * Opens the file at [path] with the platform's own call; it may throw what [toFailure] knows. It runs on [lane], where a call that reads the
 * disk is at home (the first open of a process loads a library there), and a descriptor that its last reader finds to be closing is let go of
 * there too.
 */
internal expect fun openFile(
    path: FilePath,
    opening: Opening,
    lane: FileLane,
): Outcome<OpenFile, Failure>

/** How an engine opens its files: the platform's own call, or the one a test hands it. */
internal fun interface FileOpens {
    fun open(
        path: FilePath,
        opening: Opening,
        lane: FileLane,
    ): Outcome<OpenFile, Failure>

    companion object {
        val Platform = FileOpens(::openFile)
    }
}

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
    /**
     * Reads up to [count] bytes that are in memory at [at] to [address]: how many came, 0 for none (**not the end of the file**: some kernels say it
     * to a read that has nothing to give), the negative `errno`, or [NO_LIBRARY]. It
     * reads no disk itself: the one that is wanted for the library was done where the file was opened.
     */
    fun readCached(
        at: Long,
        address: Long,
        count: Int,
    ): Long

    fun close()

    companion object {
        /** The answer of a descriptor whose library for these reads is not there: no `errno` is this. */
        const val NO_LIBRARY: Long = Long.MIN_VALUE
    }
}

/**
 * The reads of [descriptor] that never wait. It is let go of when it is closed and no read uses it, whichever comes last. When the last
 * is a read, on whatever thread called it, the letting go is given to [handOver]: a close is a call the caller's thread may not make.
 */
internal class DescriptorReads(
    private val descriptor: Descriptor,
    private val handOver: (close: () -> Unit) -> Unit,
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
                // Not the end: Linux 5.9 and 5.10 say 0 to a no-wait read of a file that goes on (readv(2), BUGS). Only the lane's own read says the end.
                got == 0L -> FromCache.NoBytes
                // Kernels before 6 say this at the end of a file that is a whole number of pages too, and the lane, which reads it, finds out: a
                // question to the system about the size would be a disk read on this thread.
                got == -EAGAIN -> FromCache.Missing
                got == Descriptor.NO_LIBRARY -> FromCache.NoLibrary
                got == -EOPNOTSUPP || got == -ENOSYS || got == -EINVAL -> FromCache.Unsupported
                else -> FromCache.Missing
            }
        } finally {
            if (uses.leave()) handOver { letGo() }
        }
    }

    fun close(): Outcome<Unit, Failure> = if (uses.close() == Uses.Close.Now) letGo() else Outcome.Ok

    /** The number is released either way, and nothing was written through it that a failure could be about. */
    private fun letGo(): Outcome<Unit, Failure> {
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
