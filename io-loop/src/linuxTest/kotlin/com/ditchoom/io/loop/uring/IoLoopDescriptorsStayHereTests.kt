@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.SeatPoller
import kotlinx.cinterop.pointed
import platform.posix.FD_CLOEXEC
import platform.posix.F_GETFD
import platform.posix.fcntl
import platform.posix.getdtablesize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A program this process starts gets none of the descriptors the loops open: one it got would keep the ring, the wake-up and the poller
 * open after they were closed here. Every descriptor of the process is read with `fcntl(fd, F_GETFD)`: no kind is looked for by name.
 */
class IoLoopDescriptorsStayHereTests {
    /** Every open descriptor of this process that a started program would get. */
    private fun inherited(): Set<Int> =
        buildSet {
            for (fd in 0 until getdtablesize()) {
                val flags = fcntl(fd, F_GETFD)
                if (flags >= 0 && flags and FD_CLOEXEC == 0) add(fd)
            }
        }

    @Test
    fun noDescriptorOfTheRingOrThePollerGoesToAProgramThisProcessStarts() =
        onAFreshRing {
            val before = inherited()
            val poller = SeatPoller()
            assertEquals(0, nop())
            val left = inherited() - before
            // The wake-up descriptor stays open for the process, so an earlier test may have made it: it is read by its number as well.
            val wake = assertIs<WakeEvent.Open>(IoUringManager.engine.wakeEvent.value).fd
            val ring = (IoUringManager.engine.ringRef.value as RingHandle.Held).ring.pointed.ring_fd
            val named = setOf(wake, ring).filter { fcntl(it, F_GETFD) and FD_CLOEXEC == 0 }
            poller.close()
            assertEquals(emptySet(), left, "descriptors of the epoll poller and the ring's wake-up")
            assertEquals(emptyList(), named, "the ring's wake-up or the ring itself")
        }
}
