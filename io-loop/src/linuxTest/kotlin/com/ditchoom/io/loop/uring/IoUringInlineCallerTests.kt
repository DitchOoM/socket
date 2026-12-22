@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.io_uring_prep_poll_add
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.POLLIN
import platform.posix.close
import platform.posix.pipe
import platform.posix.pthread_self
import platform.posix.write
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A caller without a thread of its own (`Dispatchers.Unconfined`) goes on where its operation completes: on the loop's thread. What it
 * does there and what waits for the loop would wait for itself.
 */
class IoUringInlineCallerTests {
    /**
     * Runs [body] inline on the loop's thread and answers what it answered: its operation is a poll of an empty pipe, so the caller is
     * suspended for certain when the pipe becomes readable, and only the loop can resume it.
     */
    private suspend fun <T> onTheLoopsThread(body: () -> T): T =
        memScoped {
            val ends = allocArray<IntVar>(2)
            check(pipe(ends) == 0) { "pipe() failed" }
            val answer = CompletableDeferred<T>()
            var loop = 0uL
            var here = 1uL
            CoroutineScope(Dispatchers.Unconfined).launch {
                IoUringManager.submitAndWait { sqe, _ ->
                    loop = pthread_self()
                    io_uring_prep_poll_add(sqe, ends[0], POLLIN.toUInt())
                }
                here = pthread_self()
                answer.complete(body())
            }
            check(write(ends[1], "x".cstr.ptr, 1uL) == 1L) { "write() to the pipe failed" }
            withTimeout(10.seconds) { answer.await() }.also {
                close(ends[0])
                close(ends[1])
                assertEquals(loop, here, "the caller was not resumed on the loop's thread")
            }
        }

    private suspend fun released(life: PollerState) = withTimeout(10.seconds) { assertIs<PollerState.Running>(life).ended.await() }

    @Test
    fun theLastSocketClosedOnTheLoopsThreadLetsTheRingGo() =
        runBlocking {
            IoUringManager.cleanup()
            assertEquals(0, IoUringManager.activeSockets, "a socket another test opened is still counted")
            val seat = IoUringManager.onSocketOpened()
            val life =
                onTheLoopsThread {
                    IoUringManager.pollerState.also { seat.close() }
                }
            released(life)
            assertEquals(0, IoUringManager.liveRings)
        }

    @Test
    fun aStopAskedForOnTheLoopsThreadEndsTheLoop() =
        runBlocking {
            IoUringManager.cleanup()
            val life = onTheLoopsThread { IoUringManager.pollerState.also { IoUringManager.cleanup() } }
            released(life)
            assertEquals(0, IoUringManager.liveRings)
        }

    @Test
    fun aFailureReportMadeOnTheLoopsThreadSaysThatItCannotAskTheLoop() =
        runBlocking {
            IoUringManager.cleanup()
            val report = onTheLoopsThread { IoUringManager.diagnosticSnapshot() }
            assertTrue("asked on the loop's own thread" in report, report)
            IoUringManager.cleanup()
        }
}
