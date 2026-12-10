package com.ditchoom.tcp.internal.nio

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.transport.SocketClosedException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference

/**
 * TLS's raw read over a transport that reads a whole chunk ([com.ditchoom.transport.IoTuning.readBufferSize]) at once: the
 * chunk is copied into TLS's ciphertext buffer, and what does not fit is kept for the next raw read, so one socket read
 * serves every record it holds. Used only under the socket's read mutex; [close] frees what is kept.
 */
internal class ReadCarry {
    @PublishedApi
    internal val state = AtomicReference<State>(State.Empty)

    /** Copies kept bytes, or else the bytes [read] returns, into [into]; returns how many. */
    suspend inline fun copyInto(
        into: BaseJvmBuffer,
        read: () -> PlatformBuffer,
    ): Int {
        val bytes =
            when (val held = state.get()) {
                // Only a close moves it from under the read mutex, and the close freed the bytes.
                is State.Held -> if (state.compareAndSet(held, State.Empty)) held.bytes else throw closed()
                State.Empty -> read()
                State.Closed -> throw closed()
            }
        val n = bytes.moveInto(into)
        // Kept for the next raw read, unless a close came meanwhile: then nobody will take them.
        if (!bytes.hasRemaining() || !state.compareAndSet(State.Empty, State.Held(bytes))) bytes.freeNativeMemory()
        return n
    }

    /** Frees what is kept; every later [copyInto] fails as closed. */
    fun close() {
        when (val kept = state.getAndSet(State.Closed)) {
            is State.Held -> kept.bytes.freeNativeMemory()
            State.Empty, State.Closed -> Unit
        }
    }

    fun closed() = SocketClosedException.General("Socket is closed.")

    sealed interface State {
        data object Empty : State

        class Held(
            val bytes: PlatformBuffer,
        ) : State

        /** The socket closed: bytes kept were freed, and nothing is kept from now. */
        data object Closed : State
    }
}

/** Moves as many bytes as fit from this buffer into [into], advancing both; returns how many. */
internal fun PlatformBuffer.moveInto(into: BaseJvmBuffer): Int {
    val from = jvmBytes
    val to = into.byteBuffer
    val n = minOf(to.remaining(), from.remaining())
    val limit = from.limit()
    from.limit(from.position() + n)
    to.put(from)
    from.limit(limit)
    return n
}

/** The NIO view a buffer wraps, whatever handle it carries. */
internal val PlatformBuffer.jvmBytes: ByteBuffer get() = (unwrapFully() as BaseJvmBuffer).byteBuffer
