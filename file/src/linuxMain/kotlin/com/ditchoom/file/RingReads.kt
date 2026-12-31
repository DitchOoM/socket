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
import platform.posix.EAGAIN
import platform.posix.EBUSY
import platform.posix.ECANCELED
import platform.posix.EINVAL
import platform.posix.ENOMEM
import platform.posix.ENOSYS
import platform.posix.EOPNOTSUPP
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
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
 * The process's ring, for as much as its sockets do not feel. One more read than [MOST_READS], or than [MOST_BYTES] have room for, is told
 * -[EBUSY]:
 *
 * - each read that ends is work for the ring's thread, and with 64 a socket's turn there takes 20 to 40 us longer, with 256 about 90;
 * - the kernel copies a read's bytes on that thread, in one go, and no socket moves meanwhile (both measured, `docs/perf-log.md`).
 */
internal object ProcessRing : SocketRing {
    /** What the kernel said the first time it was asked for a ring. */
    private enum class Given { Yes, No }

    private val given = AtomicReference(Given.Yes)

    private val reads = AtomicInt(0)
    private val bytes = AtomicLong(0)

    override fun isTurning(): Boolean = IoUringManager.activeSockets > 0 && given.load() == Given.Yes

    override suspend fun read(
        fd: Int,
        at: Long,
        into: Long,
        count: Int,
    ): Int {
        if (!enter(count)) return -EBUSY
        IoUringManager.onFileReadBegun()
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
            IoUringManager.onFileReadEnded()
            leave(count)
        }
    }

    private fun enter(count: Int): Boolean {
        // Refused without being counted: it would keep the others out meanwhile.
        if (count > MOST_BYTES) return false
        val isOneOfFew = reads.addAndFetch(1) <= MOST_READS
        val hasRoom = bytes.addAndFetch(count.toLong()) <= MOST_BYTES
        if (isOneOfFew && hasRoom) return true
        leave(count)
        return false
    }

    private fun leave(count: Int) {
        reads.addAndFetch(-1).let { }
        bytes.addAndFetch(-count.toLong()).let { }
    }

    const val MOST_READS = 64
    const val MOST_BYTES = 256L * 1024
}

/**
 * Reads what is not in memory through the ring the process's sockets are on, as many at once as the lane has places: the drive gets them
 * together, and no thread waits for any of them. A process without an open socket has no ring, and one is not made for a file: its reads
 * wait on [lane], and so does each one the ring has no room for, as a large one never finds, or the kernel no such operation.
 */
internal class RingReads(
    private val handle: PosixHandle,
    private val lane: Reads,
    private val ring: SocketRing,
) : Reads {
    override suspend fun read(
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<ReadAt, FileNotRead> {
        if (!ring.isTurning()) return lane.read(at, into)
        var refused = 0
        val beside =
            handle.lane.beside {
                handle.use { fd ->
                    val got = answerOf(into) { address, room -> ring.read(fd, at.fromStart, address, room).toLong() }
                    if (got < 0) refused = -got.toInt()
                    got.toReadAt(handle.path)
                }
            }
        val answer = beside.asFileNotRead()
        return if (refused in NOT_THE_FILES) lane.read(at, into) else answer
    }

    private companion object {
        /**
         * Answers about the ring and not the file: no ring, no room in it, no such operation, a ring that was stopped, and a read the kernel
         * had no way to wait for (it says EAGAIN when it would have to and has no thread or memory for it) or
         * had no memory for (ENOMEM). An interrupted one (EINTR) was made again before it comes here.
         */
        val NOT_THE_FILES = setOf(ENOSYS, EBUSY, EINVAL, EOPNOTSUPP, ECANCELED, EAGAIN, ENOMEM)
    }
}
