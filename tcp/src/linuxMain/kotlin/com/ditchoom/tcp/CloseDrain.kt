package com.ditchoom.tcp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.RingCompletion
import com.ditchoom.io.loop.uring.linux.io_uring_prep_recv
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.nativeHeap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicReference
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * What a graceful close does with its descriptor once our direction has ended (the FIN is sent): reads and drops what the peer
 * still sends, through the ring, until the peer's end, an error, an [abort] or [limit] on the connection's own clock, and then
 * runs [onEnded], which closes the descriptor. Closing a socket with bytes the peer sent unread resets the connection, and a
 * reset lets the peer's stack throw away what it has not read: our data and our close_notify.
 *
 * No thread waits and a connection holds no memory for it: every drain receives into the one [DropSink]. A receive in flight is
 * cancelled and its completion awaited before [onEnded] runs, so the kernel never writes into memory after it is freed.
 */
@OptIn(ExperimentalForeignApi::class, InternalIoApi::class)
internal class CloseDrain(
    private val fd: Int,
    private val limit: Duration,
    private val marks: TimeSource,
    /** Runs once, after the last receive ended; told whether the connection is to be reset (an [abort] came first). */
    private val onEnded: (reset: Boolean) -> Unit,
) {
    private val aborted = AtomicInt(0)
    private val job = AtomicReference<Job?>(null)

    /**
     * Starts draining, once. An [abort] may come before it, during it or after it: each side writes its own word first and then reads
     * the other's, so whichever comes second cancels the job, and a job cancelled before it ran still runs [onEnded] (atomic start).
     */
    fun start() {
        val started = scope.launch(start = CoroutineStart.ATOMIC) { drain() }
        job.value = started
        if (aborted.value != 0) started.cancel()
    }

    /** Ends the drain now and has the connection reset. A drain that already ended has nothing to reset: this does nothing. */
    fun abort() {
        aborted.value = 1
        job.value?.cancel()
    }

    private suspend fun drain() {
        try {
            val began = marks.markNow()
            while (true) {
                val remaining = limit - began.elapsedNow()
                if (remaining <= Duration.ZERO || aborted.value != 0) break
                val completion =
                    IoUringManager.submitAndWait(remaining, marks) { sqe, _ ->
                        io_uring_prep_recv(sqe, fd, DropSink.address, DropSink.SIZE.convert(), 0)
                    }
                when (completion) {
                    // The peer's end (0) or an error: the drain is over.
                    is RingCompletion.Kernel -> if (completion.result <= 0) break
                    // The receive was cancelled at the limit: the drain is over.
                    RingCompletion.DeadlineExpired -> break
                }
            }
        } catch (_: Throwable) {
            // Cancelled by an abort, or the ring failed: either way the descriptor closes now.
        } finally {
            withContext(NonCancellable) { onEnded(aborted.value != 0) }
        }
    }

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}

/**
 * Where every drain's receives land: one buffer for the process's ring, never one for each connection. Its bytes are never read,
 * so receives of different connections writing into it at once cost nothing. It lives as long as the process, so it outlives
 * every receive the kernel holds.
 */
@OptIn(ExperimentalForeignApi::class)
internal object DropSink {
    const val SIZE = 16 * 1024
    val address: CPointer<ByteVar> by lazy { nativeHeap.allocArray<ByteVar>(SIZE) }
}
