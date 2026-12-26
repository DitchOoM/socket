@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.loop.edge.ReadinessSeat
import com.ditchoom.io.loop.edge.closedErrno
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.EBADF
import platform.posix.EPERM
import platform.posix.O_RDONLY
import platform.posix.close
import platform.posix.open
import platform.posix.pipe
import platform.posix.write
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** A wait on a descriptor the kernel refuses to watch ends, and says the kernel's reason: it is no close of ours. */
class RefusedWaitTests {
    private fun waitOn(
        socket: SocketRef,
        ends: Readiness,
    ): Int =
        runBlocking {
            withTimeout(30_000) {
                val seat = ReadinessSeat(socket, Ops.READ, ChannelLoopGroup.shared.next { throw it }) { }
                assertSame(ends, seat.awaitIncoming())
                seat.closedErrno()
            }
        }

    @Test
    fun aRefusedWaitSaysTheKernelsReason() {
        val file = open("/proc/self/exe", O_RDONLY) // epoll watches no regular file
        try {
            assertEquals(-EPERM, waitOn(SocketRef { PollHandle.Descriptor(file) }, Readiness.Refused))
        } finally {
            close(file)
        }
    }

    @Test
    fun aWaitOnASocketThatIsGoneSaysSo() = assertEquals(-EBADF, waitOn(SocketRef { PollHandle.NotPolled }, Readiness.Closed))

    /** A refusal passes (memory, the user's limit of watches): the same seat's next wait asks again, and is told of what arrives. */
    @Test
    fun aSeatThatWasRefusedOnceWaitsAgain() =
        runBlocking<Unit> {
            withTimeout(30_000) {
                val pipe = IntArray(2)
                check(pipe.usePinned { pipe(it.addressOf(0)) } == 0)
                val file = open("/proc/self/exe", O_RDONLY)
                var watched = file
                val loop = ChannelLoopGroup.shared.next { throw it }
                val seat = ReadinessSeat(SocketRef { PollHandle.Descriptor(watched) }, Ops.READ, loop) { }
                repeat(2) { assertSame(Readiness.Refused, seat.awaitIncoming()) }
                assertEquals(-EPERM, seat.closedErrno())
                watched = pipe[0]
                val waiting = async(start = CoroutineStart.UNDISPATCHED) { seat.awaitIncoming() }
                assertEquals(1, byteArrayOf(1).usePinned { write(pipe[1], it.addressOf(0), 1.convert()) }.toInt())
                assertSame(Readiness.Ready, waiting.await())
                seat.close()
                (pipe.toList() + file).forEach { close(it) }
            }
        }
}
