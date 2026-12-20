@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.io_uring_prep_poll_add
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.ETIMEDOUT
import platform.posix.POLLIN
import platform.posix.close
import platform.posix.pipe
import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * The ring's own deadline is not the kernel's `ETIMEDOUT`. TCP ends with that code when its retransmission, probe or keepalive
 * timer gives up, on the same receive or send result, so an operation our deadline cancelled must not report it: the caller
 * could not tell "we stopped waiting" from "the kernel gave up on the peer". Red before: the poller completed it with `-ETIMEDOUT`.
 */
class IoUringDeadlineIsNotAKernelErrnoTests {
    @Test
    fun anOperationOurDeadlineCancelledDoesNotReportTheKernelsTimedOut(): Unit =
        runBlocking {
            memScoped {
                val fds = allocArray<IntVar>(2)
                check(pipe(fds) == 0) { "pipe failed" }
                val readEnd = fds[0]
                val writeEnd = fds[1]
                try {
                    val virtual = TestTimeSource()
                    val parked =
                        kotlinx.coroutines.async(
                            kotlinx.coroutines.Dispatchers.Default,
                            start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED,
                        ) {
                            IoUringManager.submitAndWait(30.seconds, virtual) { sqe, _ ->
                                io_uring_prep_poll_add(sqe, readEnd, POLLIN.convert())
                            }
                        }
                    virtual += 31.seconds
                    val result = withTimeout(10.seconds) { parked.await() }
                    assertNotEquals(-ETIMEDOUT, result, "our deadline reported the code the kernel uses when TCP itself gives up")
                } finally {
                    close(readEnd)
                    close(writeEnd)
                }
            }
        }
}
