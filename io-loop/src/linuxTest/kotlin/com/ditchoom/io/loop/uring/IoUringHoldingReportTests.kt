@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.io_uring_prep_poll_add
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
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
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A failure report names what the ring still holds: each operation's kind, descriptor and deadline. A socket that stays counted
 * open for a reason nobody can see is told by the operation that never ended, so this report has to say it is there.
 */
@OptIn(ExperimentalForeignApi::class)
class IoUringHoldingReportTests {
    @Test
    fun theReportNamesAnOperationWithoutADeadlineAndOneWithIt(): Unit =
        runBlocking {
            memScoped {
                val fds = allocArray<IntVar>(2)
                check(pipe(fds) == 0) { "pipe failed" }
                val readEnd = fds[0]
                val writeEnd = fds[1]
                try {
                    val bounded = CompletableDeferred<Unit>()
                    val unbounded = CompletableDeferred<Unit>()
                    val withDeadline =
                        async(Dispatchers.Default) {
                            IoUringManager.submitAndWait(expiryAfter(1.seconds * 600, TimeSource.Monotonic)) { sqe, _ ->
                                io_uring_prep_poll_add(sqe, readEnd, POLLIN.convert())
                                bounded.complete(Unit)
                            }
                        }
                    val withoutDeadline =
                        async(Dispatchers.Default) {
                            IoUringManager.submitAndWait { sqe, _ ->
                                io_uring_prep_poll_add(sqe, readEnd, POLLIN.convert())
                                unbounded.complete(Unit)
                            }
                        }
                    // Prepared on the loop's thread: from here the loop holds both, whatever its speed.
                    withTimeout(10.seconds) {
                        bounded.await()
                        unbounded.await()
                    }
                    val report = withContext(Dispatchers.Default) { IoUringManager.diagnosticSnapshot() }
                    val holds = report.lines().filter { it.contains("op=POLL_ADD fd=$readEnd addr=") }
                    assertTrue(holds.size == 2, "the report names both operations on descriptor $readEnd:\n$report")
                    assertTrue(holds.any { it.contains("deadline=none") }, "one has no deadline:\n$report")
                    assertTrue(holds.any { it.contains("deadline=in ") }, "one has its deadline named:\n$report")
                    val byte = allocArray<ByteVar>(1)
                    byte[0] = 'x'.code.toByte()
                    check(write(writeEnd, byte, 1.convert()) == 1L)
                    withTimeout(10.seconds) {
                        withDeadline.await()
                        withoutDeadline.await()
                    }
                } finally {
                    close(readEnd)
                    close(writeEnd)
                }
            }
        }
}
