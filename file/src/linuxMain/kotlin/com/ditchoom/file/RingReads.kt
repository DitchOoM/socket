@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.io.loop.uring.IoUringFailure
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.linux.io_uring_prep_read
import com.ditchoom.outcome.Outcome
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toCPointer
import platform.posix.EBUSY
import platform.posix.ECANCELED
import platform.posix.EINVAL
import platform.posix.ENOSYS
import platform.posix.EOPNOTSUPP
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference

/** The ring the sockets of this process are on. */
internal interface SocketRing {
    /** Whether a socket is open, and so the ring is there, and it lets files be read. */
    fun isTurning(): Boolean

    /** Reads [count] bytes at [at] to the address [into]: how many came, or the negative `errno`; -[ENOSYS] when there is no ring. */
    suspend fun read(
        fd: Int,
        at: Long,
        into: Long,
        count: Int,
    ): Int
}

/**
 * The process's ring. At most [MOST_READS] reads are on it at once, one more is told -[EBUSY]: each one that ends is work for the
 * ring's thread, and with 64 a socket's turn there takes 20 to 40 us longer, with 256 about 90 (measured, `docs/perf-log.md`; a drive whose
 * queue others keep full adds nothing to that).
 */
internal object ProcessRing : SocketRing {
    /** What the kernel said the first time it was asked for a ring. */
    private enum class Given { Yes, No }

    private val given = AtomicReference(Given.Yes)

    private val reading = AtomicInt(0)

    override fun isTurning(): Boolean = IoUringManager.activeSockets > 0 && given.load() == Given.Yes

    override suspend fun read(
        fd: Int,
        at: Long,
        into: Long,
        count: Int,
    ): Int {
        if (reading.addAndFetch(1) > MOST_READS) {
            reading.addAndFetch(-1)
            return -EBUSY
        }
        // Counted like a socket for as long as it takes: when the last socket closes meanwhile, the ring is still let go, by this.
        val seat = IoUringManager.onSocketOpened()
        try {
            return IoUringManager.submitAndWait {
                sqe,
                _,
                ->
                io_uring_prep_read(sqe, fd, into.toCPointer<ByteVar>(), count.toUInt(), at.toULong())
            }
        } catch (_: IoUringFailure) {
            given.store(Given.No)
            return -ENOSYS
        } finally {
            seat.close()
            reading.addAndFetch(-1)
        }
    }

    private const val MOST_READS = 64
}

/**
 * Reads what is not in memory through the ring the process's sockets are on, as many at once as the lane has places: the drive gets them
 * together, and no thread waits for any of them. A process without an open socket has no ring, and one is not made for a file: its reads
 * wait on [lane], and so does each one the ring has no room for or the kernel no such operation.
 */
internal class RingReads(
    private val handle: PosixHandle,
    private val lane: Reads,
    private val ring: SocketRing,
) : Reads {
    override suspend fun read(
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<ReadAt> {
        if (!ring.isTurning()) return lane.read(at, into)
        var refused = 0
        val answer =
            handle.lane.beside {
                handle.use { fd ->
                    val got = answerOf(into) { address, room -> ring.read(fd, at.fromStart, address, room).toLong() }
                    if (got < 0) refused = -got.toInt()
                    got.toReadAt(handle.path)
                }
            }
        return if (refused in NOT_THE_FILES) lane.read(at, into) else answer
    }

    private companion object {
        /** Answers about the ring and not the file: no ring, no room in it, no such operation, a ring that was stopped. */
        val NOT_THE_FILES = setOf(ENOSYS, EBUSY, EINVAL, EOPNOTSUPP, ECANCELED)
    }
}
