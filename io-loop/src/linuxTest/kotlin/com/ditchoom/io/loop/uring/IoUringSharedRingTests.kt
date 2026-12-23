@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.io_uring_prep_nop
import com.ditchoom.io.loop.uring.linux.io_uring_prep_poll_add
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.POLLIN
import platform.posix.close
import platform.posix.pipe
import platform.posix.read
import platform.posix.write
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What the ring does for others beside the sockets, and what it owes the sockets then. */
class IoUringSharedRingTests {
    private suspend fun withPipe(use: suspend (readEnd: Int, writeEnd: Int) -> Unit) =
        memScoped {
            val ends = allocArray<IntVar>(2)
            check(pipe(ends) == 0) { "pipe() failed" }
            try {
                use(ends[0], ends[1])
            } finally {
                close(ends[0])
                close(ends[1])
            }
        }

    private fun wake(writeEnd: Int) = memScoped { check(write(writeEnd, "x".cstr.ptr, 1uL) == 1L) { "write() to the pipe failed" } }

    @Test
    fun aReadOfAFileIsNoSocketAndTheRingGoesOnceTheLastReadIsOver() =
        runBlocking {
            IoUringManager.cleanup()
            assertEquals(0, IoUringManager.activeSockets, "a socket another test opened is still counted")
            withPipe { readEnd, writeEnd ->
                val seat = IoUringManager.onSocketOpened()
                IoUringManager.onFileReadBegun()
                val reading =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_poll_add(sqe, readEnd, POLLIN.toUInt()) }
                    }
                assertEquals(1, IoUringManager.activeSockets)
                assertEquals(1, IoUringManager.activeFileReads)
                assertTrue("activeSockets=1 activeFileReads=1" in IoUringManager.diagnosticSnapshot())
                val life = assertIs<PollerState.Running>(IoUringManager.engine.pollerState)
                // The last socket: its release is refused, since the read is on the ring.
                seat.close()
                assertEquals(0, IoUringManager.activeSockets)
                assertEquals(1, IoUringManager.liveRings)
                wake(writeEnd)
                assertTrue(withTimeout(10.seconds) { reading.await() } > 0)
                IoUringManager.onFileReadEnded()
                withTimeout(10.seconds) { life.ended.await() }
                assertEquals(0, IoUringManager.liveRings)
            }
        }

    /** The loop is held inside one operation's preparation until more operations wait than the submission queue has places. */
    @Test
    fun moreOperationsAtOnceThanTheQueueHasPlacesAllRun() =
        runBlocking {
            IoUringManager.cleanup()
            withPipe { readEnd, writeEnd ->
                val first =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        IoUringManager.submitAndWait { sqe, _ ->
                            memScoped { read(readEnd, allocArray<IntVar>(1), 1uL) }
                            io_uring_prep_nop(sqe)
                        }
                    }
                val rest =
                    List(IoUringManager.engine.queueDepth * 2) {
                        async(start = CoroutineStart.UNDISPATCHED) { IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) } }
                    }
                wake(writeEnd)
                val ended = withTimeout(10.seconds) { (rest + first).awaitAll() }
                assertEquals(0, ended.count { it != 0 }, "operations failed because others came with them")
            }
            IoUringManager.cleanup()
        }
}
