@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.io_uring_prep_nop
import com.ditchoom.io.loop.uring.linux.io_uring_prep_poll_add
import kotlinx.cinterop.CPointer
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
import platform.posix.AF_UNIX
import platform.posix.POLLIN
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.errno
import platform.posix.pipe
import platform.posix.pthread_self
import platform.posix.socketpair
import platform.posix.write
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** Runs [test] on a ring of its own, and ends whatever it left on the ring: a test that failed waits for nothing. */
internal fun onAFreshRing(test: suspend CoroutineScope.() -> Unit) =
    runBlocking {
        IoUringManager.cleanup()
        try {
            test()
        } finally {
            IoUringManager.cleanup()
        }
    }

/** Two descriptors made by [open], closed at the end. */
internal suspend fun <R> withEnds(
    open: (CPointer<IntVar>) -> Int,
    use: suspend (Int, Int) -> R,
): R =
    memScoped {
        val ends = allocArray<IntVar>(2)
        check(open(ends) == 0) { "no descriptors: errno=$errno" }
        try {
            use(ends[0], ends[1])
        } finally {
            close(ends[0])
            close(ends[1])
        }
    }

internal suspend fun <R> withSockets(use: suspend (Int, Int) -> R): R = withEnds({ socketpair(AF_UNIX, SOCK_STREAM, 0, it) }, use)

/** An operation that does nothing: once it ended, everything submitted before it is with the kernel. */
internal suspend fun nop(engine: IoUringEngine = IoUringManager.engine): Int =
    withTimeout(10.seconds) {
        engine.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) }
    }

/**
 * Runs [body] inline on the loop's thread and answers what it answered: its operation is a poll of an empty pipe, so the caller is
 * suspended for certain when the pipe becomes readable, and only the loop can resume it.
 */
internal suspend fun <T> onTheLoopsThread(
    engine: IoUringEngine = IoUringManager.engine,
    body: () -> T,
): T =
    memScoped {
        val ends = allocArray<IntVar>(2)
        check(pipe(ends) == 0) { "pipe() failed" }
        val answer = CompletableDeferred<T>()
        var loop = 0uL
        var here = 1uL
        CoroutineScope(Dispatchers.Unconfined).launch {
            engine.submitAndWait { sqe, _ ->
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

/** Runs [test] on an engine of its own whose ring setup is [queueInit] (the real one is `IoUringManager.engine.queueInit`); the process's engine is not touched. */
internal suspend fun withQueueInit(
    queueInit: QueueInit,
    test: suspend (IoUringEngine) -> Unit,
) {
    val engine = IoUringEngine(RealRingKernel, queueInit)
    try {
        test(engine)
    } finally {
        engine.cleanup()
    }
}
