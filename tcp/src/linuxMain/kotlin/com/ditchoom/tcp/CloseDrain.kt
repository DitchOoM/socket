@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.Begins
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.uring.Expiry
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.RingCompletion
import com.ditchoom.io.loop.uring.linux.io_uring_prep_recv
import com.ditchoom.io.startOwed
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import platform.posix.ioctl
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicReference

/**
 * What a graceful close does with its descriptor once our direction has ended (the FIN is sent): reads and drops what the peer
 * still sends, first what is there already, then through the ring, until the peer's end, an error, an [abort] or [until] on the
 * connection's own clock ([dropWhatComes]), and then runs [onEnded], which closes the descriptor. Closing a socket with bytes the
 * peer sent unread resets the connection, and a reset lets the peer's stack throw away what it has not read: our data and our close_notify.
 *
 * No thread waits and a connection holds no memory for it: every drain receives into the one [DropSink]. A receive in flight is
 * cancelled and its completion awaited before [onEnded] runs, so the kernel never writes into memory after it is freed.
 */
@OptIn(ExperimentalForeignApi::class)
internal class CloseDrain(
    private val fd: Int,
    /** The moment the drain ends at the latest, whatever the peer still sends: fixed by the close, the same for every receive. */
    private val until: Expiry,
    /** Runs once, after the last receive ended; told whether the connection is to be reset (an [abort] came first). */
    private val onEnded: (reset: Boolean) -> Unit,
) {
    private val aborted = AtomicInt(0)
    private val job = AtomicReference<Job?>(null)

    /**
     * Starts draining, once. An [abort] may come before it, during it or after it: each side writes its own word first and then reads
     * the other's, so whichever comes second cancels the job, and a job cancelled before it ran still runs [onEnded].
     */
    fun start() {
        val started = scope.startOwed(begins = Begins.WhileActive, work = { drain() }) { onEnded(aborted.value != 0) }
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
            dropWhatComes(queued = { unreadBytes(fd) }, now = ::dropNow, passed = until::hasPassed) {
                receiveOnRing()
            }
        } catch (_: Throwable) {
            // Cancelled by an abort, or the ring failed: either way the descriptor closes now.
        }
    }

    /** The next bytes, or the end. The ring waits for them itself: an answer that asks for the receive again gets it after a pause. */
    private suspend fun receiveOnRing(): Dropped {
        var step = 0
        while (true) {
            val completion =
                IoUringManager.submitAndWait(until) { sqe, _ ->
                    io_uring_prep_recv(sqe, fd, DropSink.address, DropSink.SIZE.convert(), 0)
                }
            when (completion) {
                is RingCompletion.Kernel -> {
                    val dropped = if (aborted.value != 0) Dropped.Over else droppedOf(completion.result)
                    if (dropped != Dropped.Nothing) return dropped
                }
                // The receive was cancelled at the limit.
                RingCompletion.DeadlineExpired -> return Dropped.Nothing
            }
            if (pauseOnRing(until, step++) == RingCompletion.DeadlineExpired) return Dropped.Nothing
        }
    }

    /** One receive of what is there, without waiting: the descriptor is this drain's alone. */
    private fun dropNow(): Dropped = if (aborted.value != 0) Dropped.Over else droppedOf(recvNow(fd, DropSink.address, DropSink.SIZE))

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}

/** What a receive that answered [result] dropped: [Dropped.Nothing] when it is to be made again ([StreamAnswer.Again]). */
internal fun droppedOf(result: Int): Dropped =
    when {
        result > 0 -> Dropped.Bytes(result)
        result < 0 && StreamAnswer.of(-result) is StreamAnswer.Again -> Dropped.Nothing
        else -> Dropped.Over
    }

/** The bytes that arrived on [fd] and nobody has read; none when the system does not say. */
@OptIn(ExperimentalForeignApi::class)
private fun unreadBytes(fd: Int): Int =
    memScoped {
        val unread = alloc<IntVar>()
        if (ioctl(fd, SIOCINQ_REQUEST.convert(), unread.ptr) == 0) unread.value else 0
    }

/** `SIOCINQ` of linux/sockios.h: bytes in the receive queue. */
private const val SIOCINQ_REQUEST = 0x541B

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
