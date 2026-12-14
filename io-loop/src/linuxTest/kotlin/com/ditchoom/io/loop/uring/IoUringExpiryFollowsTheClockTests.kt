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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.ETIMEDOUT
import platform.posix.POLLIN
import platform.posix.close
import platform.posix.pipe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/**
 * An operation's bound is measured on the clock its caller names, not on the machine's: a bound of 30 s on a virtual clock
 * does not run out while that clock stands still, however long the kernel waits, and ends within one poll slice of the clock
 * passing it. Red before: the ring measured every bound on the process's own clock, so a simulation could not move it.
 */
class IoUringExpiryFollowsTheClockTests {
    @Test
    fun aBoundOnAVirtualClockEndsWhenThatClockPassesItAndNotBefore(): Unit =
        runBlocking {
            memScoped {
                val fds = allocArray<IntVar>(2)
                check(pipe(fds) == 0) { "pipe failed" }
                val readEnd = fds[0]
                val writeEnd = fds[1]
                try {
                    val virtual = TestTimeSource()
                    val began = TimeSource.Monotonic.markNow()
                    val parked =
                        async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                            IoUringManager.submitAndWait(30.seconds, virtual) { sqe, _ ->
                                io_uring_prep_poll_add(sqe, readEnd, POLLIN.convert())
                            }
                        }
                    // Several slices of real time with the virtual clock still: the bound does not run out.
                    delay(2.5.seconds)
                    assertTrue(parked.isActive, "the bound ran out while its clock stood still")
                    virtual += 31.seconds
                    val result = withTimeout(10.seconds) { parked.await() }
                    assertEquals(-ETIMEDOUT, result, "the operation ended as timed out once its clock passed the bound")
                    assertTrue(began.elapsedNow() < 20.seconds, "it ended on the virtual clock, long before 30 real seconds")
                } finally {
                    close(readEnd)
                    close(writeEnd)
                }
            }
        }
}
