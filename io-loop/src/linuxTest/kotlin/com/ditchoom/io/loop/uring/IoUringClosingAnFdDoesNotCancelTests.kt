@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.io_uring_prep_poll_add
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import platform.posix.POLLIN
import platform.posix.close
import platform.posix.pipe
import platform.posix.write
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Closing a descriptor does not end an io_uring request that already holds it: the request keeps its own file reference (the kernel's
 * `io_file_get_normal`), so only a cancel request or the ring's teardown ends it. This is why a close here cancels what its lanes
 * have parked (`SocketDescriptor.cancelParked`) instead of leaving the cancel to the descriptor's close. Pinned with a poll on a pipe
 * whose read end is closed after the ring holds the poll: data written afterwards still completes it, readable, not `-ECANCELED`.
 */
class IoUringClosingAnFdDoesNotCancelTests {
    @Test
    fun aPollTheRingHoldsOutlivesTheCloseOfItsDescriptor(): Unit =
        runBlocking {
            memScoped {
                val fds = allocArray<IntVar>(2)
                check(pipe(fds) == 0) { "pipe failed" }
                val readEnd = fds[0]
                val writeEnd = fds[1]
                try {
                    val prepared = CompletableDeferred<Unit>()
                    val poll =
                        async(Dispatchers.Default) {
                            IoUringManager.submitAndWait(expiryAfter(1.seconds * 600, TimeSource.Monotonic)) { sqe, _ ->
                                io_uring_prep_poll_add(sqe, readEnd, POLLIN.convert())
                                prepared.complete(Unit)
                            }
                        }
                    withTimeout(10.seconds) { prepared.await() }
                    // The report is answered after the loop's submit: from here the kernel holds the poll.
                    val report = withContext(Dispatchers.Default) { IoUringManager.diagnosticSnapshot() }
                    assertTrue("op=POLL_ADD fd=$readEnd addr=" in report, "the ring holds the poll:\n$report")
                    close(readEnd)
                    val byte = allocArray<ByteVar>(1)
                    byte[0] = 'x'.code.toByte()
                    check(
                        write(writeEnd, byte, 1.convert()) == 1L,
                    ) { "the pipe's write end must still take a byte: its reader is the ring's" }
                    val ended = assertIs<RingCompletion.Kernel>(withTimeout(10.seconds) { poll.await() })
                    assertTrue((ended.result and POLLIN) != 0, "the poll completed readable, not cancelled by the close: ${ended.result}")
                } finally {
                    close(writeEnd)
                }
            }
        }
}
