package com.ditchoom.socket.nio.seat

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.unwrapFully
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicReference

/**
 * Never shipped: [SeatReader] with a buffer in each `Ahead`, so the loop drops read interest by copying the buffer from
 * one to the other. A model checker's control, which MUST fail: the reader takes the copied buffer and leaves another
 * unread in the first, and the loop then publishes the copy. Trimmed to what that model drives.
 */
internal class CopiedAheadReader(
    private val channel: ChannelRead,
    private val buffers: ChunkSource,
    private val loopSide: ReadInterest,
) : ModelledReader {
    private sealed interface State {
        data object IdleArmed : State

        data object IdleUnarmed : State

        class Waiting(
            val reader: CancellableContinuation<Unit>,
        ) : State

        class Ahead(
            val then: State,
        ) : State {
            lateinit var buffer: PlatformBuffer
        }

        class Failed(
            val cause: Throwable,
        ) : State
    }

    private val state = AtomicReference<State>(State.IdleUnarmed)
    private val aheadArmed = State.Ahead(State.IdleArmed)
    private val aheadUnarmed = State.Ahead(State.IdleUnarmed)

    override suspend fun read(): PlatformBuffer {
        while (true) {
            when (val now = state.get()) {
                is State.Ahead -> {
                    val bytes = now.buffer
                    if (state.compareAndSet(now, now.then)) return bytes
                }
                is State.Failed -> throw now.cause
                is State.Waiting -> throw ConcurrentRead()
                State.IdleArmed, State.IdleUnarmed -> {
                    val buffer = buffers.take()
                    if (channel.read(byteBufferOf(buffer)) > 0) return buffer.also { it.resetForRead() }
                    buffers.giveBack(buffer)
                    suspendCancellableCoroutine { park(it) }
                }
            }
        }
    }

    private fun park(cont: CancellableContinuation<Unit>) {
        while (true) {
            val now = state.get()
            if (now is State.Ahead || now is State.Failed) return cont.resumeWith(Result.success(Unit))
            if (state.compareAndSet(now, State.Waiting(cont))) {
                if (now === State.IdleUnarmed) loopSide.armRead()
                return
            }
        }
    }

    override fun unread(buffer: PlatformBuffer) {
        while (true) {
            val now = state.get()
            if (now is State.Failed) return buffers.giveBack(buffer)
            val ahead = if (now === State.IdleArmed) aheadArmed else aheadUnarmed
            ahead.buffer = buffer
            if (state.compareAndSet(now, ahead)) return
        }
    }

    override fun readable(): Boolean {
        while (true) {
            when (val now = state.get()) {
                is State.Waiting -> {
                    val buffer = buffers.take()
                    if (channel.read(byteBufferOf(buffer)) == 0) {
                        buffers.giveBack(buffer)
                        return true
                    }
                    buffer.resetForRead()
                    aheadArmed.buffer = buffer
                    if (state.compareAndSet(now, aheadArmed)) now.reader.resumeWith(Result.success(Unit)) else buffers.giveBack(buffer)
                    return true
                }
                State.IdleArmed -> if (state.compareAndSet(now, State.IdleUnarmed)) return false
                aheadArmed -> {
                    aheadUnarmed.buffer = aheadArmed.buffer
                    if (state.compareAndSet(now, aheadUnarmed)) return false
                }
                else -> return false
            }
        }
    }

    override fun fail(cause: Throwable) {
        when (val was = state.getAndSet(State.Failed(cause))) {
            is State.Waiting -> was.reader.resumeWith(Result.success(Unit))
            is State.Ahead -> buffers.giveBack(was.buffer)
            else -> Unit
        }
    }

    override fun expire(due: Long) = Unit

    private fun byteBufferOf(buffer: PlatformBuffer) = (buffer.unwrapFully() as BaseJvmBuffer).byteBuffer
}
