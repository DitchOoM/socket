@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.socket.nio.seat

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.loop.resumeOffThisThread
import com.ditchoom.socket.wrapJvmException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference

/**
 * Who may read the channel, and what a read finds. The reader reads it itself while [Idle] (the loop never does), and
 * the loop reads it while a reader waits or after one gave up ([Waiting], [Abandoned]); so the channel always has one
 * reader, and bytes keep their order.
 */
private sealed interface ReadState {
    /** Nobody waits and nothing is read ahead: the next read reads the channel on its own thread. */
    data object Idle : ReadState

    /** A reader waits; the loop reads for it when the channel is readable. */
    class Waiting(
        val reader: CancellableContinuation<PlatformBuffer>,
        val eof: () -> Throwable,
    ) : ReadState

    /** The reader that waited gave up (a deadline): the loop still reads, and keeps the bytes for the next read. */
    data object Abandoned : ReadState

    /** Bytes the loop read with nobody waiting: the next read takes them. */
    class Ahead(
        val buffer: PlatformBuffer,
    ) : ReadState

    /** The peer finished sending. */
    data object Finished : ReadState

    /** The channel failed or closed: every read from now fails with [cause]. */
    class Failed(
        val cause: Throwable,
    ) : ReadState
}

/**
 * A seat's read side. A read takes bytes read ahead, else reads the channel inline (no loop, no hand-off) and only
 * when nothing is there waits for the loop, which reads into a pooled buffer and hands it over. One reader at a time
 * (the socket's read mutex); the loop's side runs only on the loop.
 */
internal class SeatReader(
    private val channel: ChannelRead,
    private val buffers: ChunkSource,
    private val loopSide: ReadInterest,
) {
    private val state = AtomicReference<ReadState>(ReadState.Idle)

    /** Bytes, never empty. Throws [eof] at the end of the stream and the failure once the channel failed. */
    suspend fun read(eof: () -> Throwable): PlatformBuffer {
        while (true) {
            when (val now = state.get()) {
                is ReadState.Ahead -> if (state.compareAndSet(now, ReadState.Idle)) return now.buffer
                ReadState.Idle -> return readInline(eof) ?: continue
                ReadState.Abandoned -> return awaitLoop(eof)
                ReadState.Finished -> throw eof()
                is ReadState.Failed -> throw now.cause
                // Only one reader at a time: a second one is a caller bug, refused before any byte moves.
                is ReadState.Waiting -> throw ConcurrentRead()
            }
        }
    }

    /** Null when the state moved under it (a close): the caller looks again. */
    private suspend fun readInline(eof: () -> Throwable): PlatformBuffer? {
        val buffer = buffers.take()
        val n =
            try {
                channel.read(byteBufferOf(buffer))
            } catch (e: IOException) {
                buffer.freeNativeMemory()
                end(ReadState.Failed(wrapJvmException(e)))
                return null
            }
        if (n > 0) {
            buffer.resetForRead()
            return buffer
        }
        buffer.freeNativeMemory()
        if (n < 0) {
            end(ReadState.Finished)
            throw eof()
        }
        return awaitLoop(eof)
    }

    /**
     * Waits for the loop's read. The state is read and claimed in one place: the loop may move it between the caller's
     * look and this wait (an abandoned read's bytes arriving as [ReadState.Ahead]), so every state is handled here.
     */
    private suspend fun awaitLoop(eof: () -> Throwable): PlatformBuffer =
        suspendCancellableCoroutine { cont ->
            val waiting = ReadState.Waiting(cont, eof)
            while (true) {
                when (val now = state.get()) {
                    // Idle arms read interest; Abandoned has it armed still.
                    ReadState.Idle, ReadState.Abandoned ->
                        if (state.compareAndSet(now, waiting)) {
                            // A reader that gives up leaves the read to the loop: what it reads waits for the next read.
                            cont.invokeOnCancellation { state.compareAndSet(waiting, ReadState.Abandoned) }
                            if (now === ReadState.Idle) loopSide.armRead()
                            return@suspendCancellableCoroutine
                        }
                    is ReadState.Ahead ->
                        if (state.compareAndSet(now, ReadState.Idle)) {
                            cont.resume(now.buffer) { _, buffer, _ -> buffer.freeNativeMemory() }
                            return@suspendCancellableCoroutine
                        }
                    ReadState.Finished, is ReadState.Failed -> {
                        cont.resumeWith(Result.failure(failureOf(now, eof)))
                        return@suspendCancellableCoroutine
                    }
                    is ReadState.Waiting -> {
                        cont.resumeWith(Result.failure(ConcurrentRead()))
                        return@suspendCancellableCoroutine
                    }
                }
            }
        }

    /** Loop thread: the channel is readable. Returns whether read interest stays on (someone still wants bytes). */
    fun readable(): Boolean {
        when (state.get()) {
            is ReadState.Waiting, ReadState.Abandoned -> Unit
            // Stale readiness: nobody asked, so the loop leaves the channel to the reader.
            else -> return false
        }
        val buffer = buffers.take()
        val n =
            try {
                channel.read(byteBufferOf(buffer))
            } catch (e: IOException) {
                buffer.freeNativeMemory()
                end(ReadState.Failed(wrapJvmException(e)))
                return false
            }
        if (n == 0) {
            buffer.freeNativeMemory()
            return true
        }
        if (n < 0) {
            buffer.freeNativeMemory()
            end(ReadState.Finished)
            return false
        }
        buffer.resetForRead()
        deliver(buffer)
        return false
    }

    private fun deliver(buffer: PlatformBuffer) {
        while (true) {
            when (val now = state.get()) {
                is ReadState.Waiting ->
                    if (state.compareAndSet(now, ReadState.Idle)) {
                        now.reader.resumeOffThisThread(buffer) { it.freeNativeMemory() }
                        return
                    }
                ReadState.Abandoned -> if (state.compareAndSet(now, ReadState.Ahead(buffer))) return
                // Closed meanwhile (or, impossibly, Idle/Ahead): nobody will take these bytes.
                else -> {
                    buffer.freeNativeMemory()
                    return
                }
            }
        }
    }

    /** Any thread: the stream ended or failed. A waiting reader learns it; bytes read ahead go back to the pool. */
    private fun end(end: ReadState) {
        while (true) {
            val now = state.get()
            when (now) {
                ReadState.Finished, is ReadState.Failed -> return
                else -> if (!state.compareAndSet(now, end)) continue
            }
            when (now) {
                is ReadState.Waiting -> now.reader.resumeOffThisThread(Result.failure(failureOf(end, now.eof)))
                is ReadState.Ahead -> now.buffer.freeNativeMemory()
                else -> Unit
            }
            return
        }
    }

    /** Any thread: the channel failed or closed with [cause]. */
    fun fail(cause: Throwable) = end(ReadState.Failed(cause))

    private fun failureOf(
        ended: ReadState,
        eof: () -> Throwable,
    ): Throwable =
        when (ended) {
            ReadState.Finished -> eof()
            is ReadState.Failed -> ended.cause
            else -> IllegalStateException("a read's wait was ended by $ended, which ends nothing")
        }

    private fun byteBufferOf(buffer: PlatformBuffer) = (buffer.unwrapFully() as BaseJvmBuffer).byteBuffer
}

/** A non-blocking read of the seat's channel: bytes read, 0 when none are there, -1 at the end of the stream. */
internal fun interface ChannelRead {
    @Throws(IOException::class)
    fun read(into: ByteBuffer): Int
}

/** Where a seat's reads get their buffers: pooled, sized once for the connection. */
internal fun interface ChunkSource {
    fun take(): PlatformBuffer
}

/** The seat's side of read interest: turns it on, on the loop. */
internal fun interface ReadInterest {
    fun armRead()
}

/** A second read started while one waited: reads are one at a time. */
internal class ConcurrentRead : IllegalStateException("a read is already waiting on this socket")
