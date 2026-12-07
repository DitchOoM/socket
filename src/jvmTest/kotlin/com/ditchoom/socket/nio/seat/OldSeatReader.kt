package com.ditchoom.socket.nio.seat

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.unwrapFully
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicReference

/** How a [SeatReader] looked before a fix: kept only as a model checker's control, which MUST fail. */
internal enum class OldReading {
    /** Before `a90508af2`: the wait claimed the state the caller saw, without looking again. */
    ClaimsWhatItSaw,

    /** Before the M2 fix: the loop hands a waiting reader its bytes across a cancellable resume. */
    HandsBytesAcrossTheResume,

    /**
     * Never shipped: read interest kept after a delivery, and a wait that skips asking for it when a flag the loop clears
     * said it was on, read before the wait is published; the loop can drop interest in between.
     */
    TrustsAnArmedFlag,
}

/** [SeatReader] as it was ([OldReading]), trimmed to what a model drives: no inline-read errors, no end of stream. */
internal class OldSeatReader(
    private val channel: ChannelRead,
    private val buffers: ChunkSource,
    private val loopSide: ReadInterest,
    private val how: OldReading,
) {
    private sealed interface State {
        data object Idle : State

        class Waiting(
            val reader: CancellableContinuation<PlatformBuffer>,
        ) : State

        data object Abandoned : State

        class Ahead(
            val buffer: PlatformBuffer,
        ) : State

        class Failed(
            val cause: Throwable,
        ) : State
    }

    private val state = AtomicReference<State>(State.Idle)

    /** [OldReading.TrustsAnArmedFlag]: whether the loop has read interest on, as the loop last said. */
    @Volatile
    private var armed = false

    suspend fun read(): PlatformBuffer {
        while (true) {
            when (val now = state.get()) {
                is State.Ahead -> if (state.compareAndSet(now, State.Idle)) return now.buffer
                State.Idle -> return readInline() ?: continue
                State.Abandoned -> return awaitLoop(now)
                is State.Failed -> throw now.cause
                is State.Waiting -> throw ConcurrentRead()
            }
        }
    }

    private suspend fun readInline(): PlatformBuffer? {
        val buffer = buffers.take()
        if (channel.read(byteBufferOf(buffer)) > 0) {
            buffer.resetForRead()
            return buffer
        }
        buffer.freeNativeMemory()
        return awaitLoop(State.Idle)
    }

    private suspend fun awaitLoop(seen: State): PlatformBuffer =
        suspendCancellableCoroutine { cont ->
            val waiting = State.Waiting(cont)
            while (true) {
                val now =
                    when (how) {
                        OldReading.ClaimsWhatItSaw -> seen
                        OldReading.HandsBytesAcrossTheResume, OldReading.TrustsAnArmedFlag -> state.get()
                    }
                val sawArmed = how == OldReading.TrustsAnArmedFlag && armed
                when (now) {
                    State.Idle, State.Abandoned ->
                        if (state.compareAndSet(now, waiting)) {
                            cont.invokeOnCancellation { state.compareAndSet(waiting, State.Abandoned) }
                            if (now === State.Idle && !sawArmed) loopSide.armRead()
                            return@suspendCancellableCoroutine
                        } else if (how == OldReading.ClaimsWhatItSaw) {
                            cont.resumeWith(Result.failure(IllegalStateException("a read's wait was ended by ${state.get()}")))
                            return@suspendCancellableCoroutine
                        }
                    is State.Ahead ->
                        if (state.compareAndSet(now, State.Idle)) {
                            cont.resume(now.buffer) { _, buffer, _ -> buffer.freeNativeMemory() }
                            return@suspendCancellableCoroutine
                        }
                    is State.Failed -> {
                        cont.resumeWith(Result.failure(now.cause))
                        return@suspendCancellableCoroutine
                    }
                    is State.Waiting -> {
                        cont.resumeWith(Result.failure(ConcurrentRead()))
                        return@suspendCancellableCoroutine
                    }
                }
            }
        }

    fun readable(): Boolean {
        when (state.get()) {
            is State.Waiting, State.Abandoned -> Unit
            else -> {
                armed = false
                return false
            }
        }
        val buffer = buffers.take()
        if (channel.read(byteBufferOf(buffer)) == 0) {
            buffer.freeNativeMemory()
            return true
        }
        buffer.resetForRead()
        while (true) {
            when (val now = state.get()) {
                is State.Waiting ->
                    if (state.compareAndSet(now, State.Idle)) {
                        now.reader.resume(buffer) { _, kept, _ -> kept.freeNativeMemory() }
                        if (how != OldReading.TrustsAnArmedFlag) return false
                        armed = true
                        return true
                    }
                State.Abandoned -> if (state.compareAndSet(now, State.Ahead(buffer))) return false
                else -> {
                    buffer.freeNativeMemory()
                    return false
                }
            }
        }
    }

    fun fail(cause: Throwable) {
        while (true) {
            val now = state.get()
            if (now is State.Failed) return
            if (!state.compareAndSet(now, State.Failed(cause))) continue
            when (now) {
                is State.Waiting -> now.reader.resumeWith(Result.failure(cause))
                is State.Ahead -> now.buffer.freeNativeMemory()
                else -> Unit
            }
            return
        }
    }

    private fun byteBufferOf(buffer: PlatformBuffer) = (buffer.unwrapFully() as BaseJvmBuffer).byteBuffer
}
