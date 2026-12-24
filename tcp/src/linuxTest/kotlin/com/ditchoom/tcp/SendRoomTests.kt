@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.loop.uring.Expiry
import com.ditchoom.io.loop.uring.RingCompletion
import com.ditchoom.testkit.atDescriptorLimit
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.posix.AF_UNIX
import platform.posix.ETIME
import platform.posix.O_RDONLY
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.open
import platform.posix.socketpair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** The wait between two sends, on a socket that has room: what it counts, and what it does when it cannot watch the socket. */
class SendRoomTests {
    @Test
    fun aWaitThatSaidNothingOfRoomDoesNotCount() =
        withRoom { descriptor, fd ->
            val room = SendRoom()
            room.awaitAfter(StreamAnswer.Again.NotReady, descriptor, fd) { true }
            assertEquals(0, room.fruitless, "its caller had given up")
            room.awaitAfter(StreamAnswer.Again.NotReady, descriptor, fd) { false }
            assertEquals(1, room.fruitless)
            room.moved()
            assertEquals(0, room.fruitless)
        }

    @Test
    fun withNoDescriptorToWatchTheSocketByAPauseTakesItsPlace() =
        withRoom { descriptor, fd ->
            descriptor.awaitRoom(fd, SocketDescriptor.Lane.Write, Expiry.Never) // the ring has its own descriptors from here on
            atDescriptorLimit(spare = 0) { assertPaused(descriptor.awaitRoom(fd, SocketDescriptor.Lane.Write, Expiry.Never)) }
        }

    @Test
    fun aDescriptorThatCannotBeWatchedIsAPauseToo() =
        runTestNoTimeSkipping(timeout = 20.seconds) {
            val file = open("/proc/self/exe", O_RDONLY)
            val descriptor = SocketDescriptor()
            descriptor.adopt(file)
            try {
                assertPaused(descriptor.withOpen { descriptor.awaitRoom(it, SocketDescriptor.Lane.Write, Expiry.Never) })
            } finally {
                descriptor.close()
            }
        }

    private fun assertPaused(completion: RingCompletion) = assertEquals(-ETIME, assertIs<RingCompletion.Kernel>(completion).result)

    private fun withRoom(block: suspend (descriptor: SocketDescriptor, fd: Int) -> Unit) =
        runTestNoTimeSkipping(timeout = 20.seconds) {
            val ends = IntArray(2)
            ends.usePinned { check(socketpair(AF_UNIX, SOCK_STREAM, 0, it.addressOf(0)) == 0) }
            val descriptor = SocketDescriptor()
            descriptor.adopt(ends[0])
            try {
                descriptor.withOpen { block(descriptor, it) }
            } finally {
                descriptor.close()
                close(ends[1])
            }
        }
}
