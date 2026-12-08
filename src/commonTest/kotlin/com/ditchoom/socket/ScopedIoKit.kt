package com.ditchoom.socket

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.socket.io.ChunkReads
import com.ditchoom.socket.io.NotNow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/** Chunks a test sends by hand; counts each one's give-backs. */
internal class ScriptedChunks : ChunkReads {
    private var undelivered: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    private val arrivals = Channel<ReadBuffer>(Channel.UNLIMITED) { undelivered = it }
    private val end = Channel<ReadResult>(Channel.UNLIMITED)
    val given = mutableListOf<ReadBuffer>()
    val back = mutableListOf<ReadBuffer>()

    fun send(text: String) {
        arrivals.trySend(bytesOf(text))
    }

    fun end(with: ReadResult) {
        end.trySend(with)
        arrivals.close()
    }

    /** The link's reads end with [thrown], a wait included. */
    fun fail(thrown: SocketException) {
        arrivals.close(thrown)
    }

    override fun now(): Any = arrivals.tryReceive().getOrNull()?.also { given += it } ?: NotNow

    override suspend fun next(deadline: Duration): ReadResult {
        val got = withTimeoutOrNull(deadline) { arrivals.receiveCatching() }
        val late = if (got == null) late() else ReadBuffer.EMPTY_BUFFER
        return when {
            late.hasRemaining() -> ReadResult.Data(late)
            got == null -> throw SocketTimeoutException(TimeoutContext.Read(deadline), LocalStall.Unsupported)
            got.exceptionOrNull() is SocketException -> throw got.exceptionOrNull()!!
            got.isClosed -> end.receive().also { end.trySend(it) }
            else -> ReadResult.Data(got.getOrThrow().also { given += it })
        }
    }

    override fun late(): ReadBuffer {
        val late = undelivered
        undelivered = ReadBuffer.EMPTY_BUFFER
        if (late.hasRemaining()) given += late
        return late
    }

    override fun giveBack(bytes: ReadBuffer) {
        back += bytes
    }
}

@OptIn(InternalSocketApi::class)
internal class ScriptedIn(
    val chunks: ScriptedChunks = ScriptedChunks(),
    override val readPolicy: ReadPolicy = ReadPolicy.UntilClosed,
) : ByteIn {
    override val scopedReads = ScopedReads(chunks)
}
