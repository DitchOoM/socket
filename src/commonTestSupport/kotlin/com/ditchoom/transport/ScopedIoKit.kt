@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.io.ByteIn
import com.ditchoom.io.Deadline
import com.ditchoom.io.LocalStall
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.erased
import com.ditchoom.io.chunk.outcomeOf
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration

/** Chunks a test sends by hand; counts each one's give-backs. */
internal class ScriptedChunks : ChunkReads {
    private var undelivered: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    private val arrivals = Channel<ReadBuffer>(Channel.UNLIMITED) { undelivered = it }
    private val end = Channel<Outcome<ReadBuffer>>(Channel.UNLIMITED)
    val given = mutableListOf<ReadBuffer>()
    val back = mutableListOf<ReadBuffer>()

    fun send(text: String) {
        arrivals.trySend(bytesOf(text))
    }

    fun end(with: End) {
        end.trySend(Outcome.failed(with))
        arrivals.close()
    }

    /** The link's reads end with [thrown], a wait included. */
    fun fail(thrown: SocketException) {
        arrivals.close(thrown)
    }

    override fun now(): Any = arrivals.tryReceive().getOrNull()?.also { given += it } ?: NotNow

    override suspend fun next(deadline: Duration): Any {
        val got = withTimeoutOrNull(deadline) { arrivals.receiveCatching() }
        val late = if (got == null) late() else ReadBuffer.EMPTY_BUFFER
        return when {
            late.hasRemaining() -> late
            got == null -> throw SocketTimeoutException(TimeoutContext.Read(deadline), LocalStall.Unsupported)
            got.exceptionOrNull() is SocketException -> throw got.exceptionOrNull()!!
            got.isClosed -> end.receive().also { end.trySend(it) }.erased()
            else -> got.getOrThrow().also { given += it }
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

    // A chunk a reader keeps goes back, counted the same, when its segments close.
    private val kept = RunRelease { back += it }

    override fun handOver(bytes: ReadBuffer): ByteSegments? = byteSegmentsOfRun(bytes, kept)
}

@OptIn(InternalSocketApi::class)
internal class ScriptedIn(
    val chunks: ScriptedChunks = ScriptedChunks(),
    override val readPolicy: Deadline = Deadline.UntilClosed,
) : ByteIn {
    override val scopedReads = ScopedReads(chunks)
}

/**
 * A link whose peer a test plays, so the read tests run over every engine that has scoped reads: the one that hands out
 * chunks by hand and counts them, and [MemoryLink], which is what the testkit's `FakeClientSocket` is made of.
 */
@OptIn(InternalSocketApi::class)
internal interface LinkRig {
    val link: ByteIn

    /** The [link]'s reads, with the owned read they share. */
    val reads: SocketReads

    /** The peer sends [text] as one chunk, a char a byte. */
    fun send(text: String)

    /** After what was sent, the peer ends the link: [End.PeerFinished] or [End.PeerReset]. */
    fun end(with: End)

    /** After what was sent, the link is lost. */
    fun fail(thrown: SocketException)

    /** The deprecated owned read, waiting for ever. */
    suspend fun owned(): Outcome<ReadBuffer>

    /** What the engine counts of the chunks it gave out; an engine that does not count passes these. */
    fun everyChunkWentBack(message: String = "")

    fun noChunkWentBack(message: String)

    fun someChunkWentBack()

    fun chunksTaken(): Int

    /** This side is done with the link: what its reads still hold goes back. */
    fun close()
}

/**
 * Gives back the idle runs the process-wide pool keeps warm for the next link. A pool that keeps runs for reuse does so on
 * purpose and within a bound, but wasm's linear memory is not garbage collected, so a class that read through it empties the pool
 * when it is done, and the wasm memory guard then sees only what the class itself failed to give back.
 */
internal fun releaseIdlePoolRuns() = BufferPool.io.trim(ByteCount.ZERO)

@OptIn(InternalSocketApi::class)
internal class ScriptedRig(
    private val chunks: ScriptedChunks = ScriptedChunks(),
) : LinkRig {
    override val link = ScriptedIn(chunks)
    override val reads get() = link.scopedReads

    override fun send(text: String) = chunks.send(text)

    override fun end(with: End) = chunks.end(with)

    override fun fail(thrown: SocketException) = chunks.fail(thrown)

    override suspend fun owned(): Outcome<ReadBuffer> = link.scopedReads.owned { outcomeOf(chunks.next(Duration.INFINITE)) }

    override fun everyChunkWentBack(message: String) = assertEquals(chunks.given.toList(), chunks.back.toList(), message)

    override fun noChunkWentBack(message: String) = assertTrue(chunks.back.isEmpty(), message)

    override fun someChunkWentBack() = assertFalse(chunks.back.isEmpty())

    override fun chunksTaken(): Int = chunks.given.size

    override fun close() = link.scopedReads.close()
}

@OptIn(InternalSocketApi::class)
internal class MemoryRig(
    private val memory: MemoryLink = MemoryLink(),
) : LinkRig {
    override val reads get() = memory.linkReads
    override val link =
        object : ByteIn {
            override val readPolicy = Deadline.UntilClosed
            override val scopedReads get() = memory.scopedReads
        }

    override fun send(text: String) = memory.enqueue(bytesOf(text))

    override fun end(with: End) =
        when (with) {
            End.PeerFinished -> memory.finish()
            is End.PeerReset -> memory.reset()
            else -> error("not an end of a read: $with")
        }

    override fun fail(thrown: SocketException) = memory.close()

    override suspend fun owned(): Outcome<ReadBuffer> = memory.read(Duration.INFINITE)

    override fun everyChunkWentBack(message: String) = Unit

    override fun noChunkWentBack(message: String) = Unit

    override fun someChunkWentBack() = Unit

    override fun chunksTaken(): Int = 0

    override fun close() = memory.scopedReads.close()
}
