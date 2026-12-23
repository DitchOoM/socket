@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.io_uring_prep_poll_add
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.ECANCELED
import platform.posix.ECONNRESET
import platform.posix.EINTR
import platform.posix.ETIMEDOUT
import platform.posix.POLLIN
import platform.posix.close
import platform.posix.pipe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * The ring's own deadline is not the kernel's `ETIMEDOUT`. TCP ends with that code when its retransmission, probe or keepalive
 * timer gives up, on the same receive or send result, so an operation our deadline cancelled must not report it: the caller
 * could not tell "we stopped waiting" from "the kernel gave up on the peer". Red before: the poller completed it with `-ETIMEDOUT`.
 */
class IoUringDeadlineIsNotAKernelErrnoTests {
    @Test
    fun anOperationOurDeadlineCancelledEndsAsTheDeadlineAndNotAsAnErrno(): Unit =
        runBlocking {
            memScoped {
                val fds = allocArray<IntVar>(2)
                check(pipe(fds) == 0) { "pipe failed" }
                val readEnd = fds[0]
                val writeEnd = fds[1]
                try {
                    val virtual = TestTimeSource()
                    val parked =
                        async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                            IoUringManager.submitAndWait(expiryAfter(30.seconds, virtual)) { sqe, _ ->
                                io_uring_prep_poll_add(sqe, readEnd, POLLIN.convert())
                            }
                        }
                    virtual += 31.seconds
                    assertEquals(RingCompletion.DeadlineExpired, withTimeout(10.seconds) { parked.await() })
                } finally {
                    close(readEnd)
                    close(writeEnd)
                }
            }
        }

    @Test
    fun anOperationOurCancelInterruptedEndsAsTheDeadlineToo() {
        // net.c turns -ERESTARTSYS into -EINTR for an operation an io-wq worker was signalled out of: our cancel did that, the kernel did none of it.
        assertEquals(RingCompletion.DeadlineExpired, completionOf(CancelState.Requested, -EINTR))
        // With no cancel requested an interrupt is the kernel's own answer, kept.
        assertEquals(-EINTR, assertIs<RingCompletion.Kernel>(completionOf(CancelState.NotRequested, -EINTR)).result)
    }

    @Test
    fun theKernelsOwnTimedOutIsNotTheDeadlineWhetherOrNotACancelWasRequested() {
        for (cancel in listOf(CancelState.NotRequested, CancelState.Requested)) {
            val completion = assertIs<RingCompletion.Kernel>(completionOf(cancel, -ETIMEDOUT), "cancel=$cancel")
            assertEquals(-ETIMEDOUT, completion.result)
        }
    }

    @Test
    fun onlyACancelledOperationsCancelledResultIsTheDeadline() {
        assertEquals(RingCompletion.DeadlineExpired, completionOf(CancelState.Requested, -ECANCELED))
        // Nobody cancelled it for a deadline: a cancelled result is the kernel's (a close's cancel, say).
        assertEquals(-ECANCELED, assertIs<RingCompletion.Kernel>(completionOf(CancelState.NotRequested, -ECANCELED)).result)
        // The operation failed or delivered before the cancel landed: what the kernel said stands.
        assertEquals(-ECONNRESET, assertIs<RingCompletion.Kernel>(completionOf(CancelState.Requested, -ECONNRESET)).result)
        assertEquals(7, assertIs<RingCompletion.Kernel>(completionOf(CancelState.Requested, 7)).result)
    }
}
