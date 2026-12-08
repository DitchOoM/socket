package com.ditchoom.socket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.outcome.LossKind
import com.ditchoom.socket.io.ChunkReads
import com.ditchoom.socket.io.NotNow
import com.ditchoom.socket.io.OrderedWrites
import com.ditchoom.socket.io.WriteRoute
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * A link of ordered bytes held in memory, behind the same [ScopedReads] and [ScopedSends] a socket has: only the bytes are
 * made up. What the peer sends is what is [enqueue]d, one call a chunk; what this side sends is [sent]. Nothing here has a
 * clock or a thread: a wait follows the coroutine scheduler it runs on. `:socket-testkit`'s `FakeClientSocket` is this
 * behind a [ClientSocket].
 */
@InternalSocketApi
@OptIn(ExperimentalAtomicApi::class)
class MemoryLink {
    private var undelivered: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    private val arrivals = Channel<ReadBuffer>(Channel.UNLIMITED) { undelivered = it }
    private val ends = Channel<ReadResult>(Channel.UNLIMITED)
    private val outgoing = AtomicReference<List<ReadBuffer>>(emptyList())

    /** How sends go: at once, or after [stallSends] only once [resumeSends]. */
    private sealed interface Sends {
        data object Free : Sends

        class Stalled(
            val resumed: CompletableDeferred<Unit>,
        ) : Sends
    }

    private val sends = AtomicReference<Sends>(Sends.Free)
    private val peerGone = AtomicReference<SocketException?>(null)

    private val reads = Reads()

    val scopedReads: ScopedReads = ScopedReads(reads)
    private val writes = Writes()

    val scopedSends: ScopedSends = ScopedSends(writes, scopedReads)

    /** What the peer sends next, as one chunk. [bytes] are copied: the caller keeps them. */
    fun enqueue(bytes: ReadBuffer) {
        val copy = BufferFactory.Default.allocate(bytes.remaining())
        val at = bytes.position()
        copy.write(bytes)
        bytes.position(at)
        copy.resetForRead()
        arrivals.trySend(copy)
    }

    /** What the peer sends next, as one chunk: [text] in UTF-8. */
    fun enqueue(text: String) {
        val bytes = BufferFactory.Default.allocate(text.length * MOST_UTF8_PER_CHAR)
        bytes.writeString(text)
        bytes.resetForRead()
        arrivals.trySend(bytes)
    }

    /** After what was enqueued, the peer finishes: [com.ditchoom.outcome.End.PeerFinished]. */
    fun finish() = ends(ReadResult.End, null)

    /** After what was enqueued, the peer resets: [com.ditchoom.outcome.End.PeerReset]. Sends fail from then on. */
    fun reset() = ends(ReadResult.Reset, SocketClosedException.ConnectionReset("The peer reset the connection."))

    /**
     * After what was enqueued, the link is lost for [kind]: [com.ditchoom.outcome.End.Lost]. Sends fail from then on.
     * Only the kinds a link itself can lose to are made here.
     */
    fun lose(kind: LossKind) {
        val thrown: SocketException =
            when (kind) {
                LossKind.Other -> SocketClosedException.General("The link was lost.", RuntimeException("lost"))
                LossKind.EndUnconfirmed -> SocketClosedException.EndUnconfirmed()
                LossKind.NetworkGone -> SocketConnectionException.NetworkUnreachable("The network is gone.")
                else -> throw IllegalArgumentException(
                    "$kind comes from a read loop or a protocol, not from a link: it cannot be made here.",
                )
            }
        peerGone.store(thrown)
        arrivals.close(thrown)
    }

    /** Everything sent so far, as one new buffer to read: asking again gives the same bytes again. */
    val sent: ReadBuffer
        get() {
            val chunks = outgoing.load()
            val all = BufferFactory.Default.allocate(chunks.sumOf { it.remaining() })
            for (chunk in chunks) {
                val at = chunk.position()
                all.write(chunk)
                chunk.position(at)
            }
            all.resetForRead()
            return all
        }

    /** Sends wait from now on, until [resumeSends] or their deadline. */
    fun stallSends() {
        val now = sends.load()
        if (now is Sends.Free) sends.compareAndSet(now, Sends.Stalled(CompletableDeferred()))
    }

    /** Sends the stall held go on, and later ones are not held. */
    fun resumeSends() {
        val now = sends.exchange(Sends.Free)
        if (now is Sends.Stalled) now.resumed.complete(Unit)
    }

    /** This side closes the link: reads and sends answer it. */
    fun close() {
        scopedReads.close()
        arrivals.close()
        peerGone.compareAndSet(null, SocketClosedException.General("The link is closed."))
        resumeSends()
    }

    /** The deprecated owned read, over the same bytes. */
    suspend fun read(deadline: Duration): ReadResult =
        scopedReads.owned {
            try {
                reads.next(deadline)
            } catch (cancelled: CancellationException) {
                val late = reads.late()
                if (late.hasRemaining()) scopedReads.keep(late)
                throw cancelled
            }
        }

    /** The deprecated owned write, over the same sink. */
    suspend fun write(
        bytes: ReadBuffer,
        deadline: Duration,
    ): BytesWritten = writes.take(bytes, deadline)

    private fun ends(
        end: ReadResult,
        gone: SocketException?,
    ) {
        if (gone != null) peerGone.store(gone)
        ends.trySend(end)
        arrivals.close()
    }

    private inner class Reads : ChunkReads {
        override fun now(): Any = arrivals.tryReceive().getOrNull() ?: NotNow

        override suspend fun next(deadline: Duration): ReadResult {
            val got = withTimeoutOrNull(deadline) { arrivals.receiveCatching() }
            val late = if (got == null) late() else ReadBuffer.EMPTY_BUFFER
            return when {
                late.hasRemaining() -> ReadResult.Data(late)
                got == null -> throw SocketTimeoutException(TimeoutContext.Read(deadline), LocalStall.Unsupported)
                got.exceptionOrNull() is SocketException -> throw got.exceptionOrNull()!!
                got.isClosed -> ends.receive().also { ends.trySend(it) }
                else -> ReadResult.Data(got.getOrThrow())
            }
        }

        override fun late(): ReadBuffer = undelivered.also { undelivered = ReadBuffer.EMPTY_BUFFER }
    }

    private inner class Writes : WriteRoute {
        private val inOrder = OrderedWrites(::take)

        override fun now(bytes: ReadBuffer): Any {
            if (sends.load() !is Sends.Free) return NotNow
            peerGone.load()?.let { return it }
            record(bytes)
            return Unit
        }

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = inOrder.write(bytes, deadline)

        suspend fun take(
            bytes: ReadBuffer,
            deadline: Duration,
        ): BytesWritten {
            val held = sends.load()
            if (held is Sends.Stalled && withTimeoutOrNull(deadline) { held.resumed.await() } == null) {
                throw SocketTimeoutException(TimeoutContext.Write(deadline), LocalStall.Unsupported)
            }
            peerGone.load()?.let { throw it }
            val count = bytes.remaining()
            record(bytes)
            return BytesWritten(count)
        }
    }

    private fun record(bytes: ReadBuffer) {
        val copy: PlatformBuffer = BufferFactory.Default.allocate(bytes.remaining())
        copy.write(bytes)
        copy.resetForRead()
        while (true) {
            val was = outgoing.load()
            if (outgoing.compareAndSet(was, was + copy)) return
        }
    }

    private companion object {
        const val MOST_UTF8_PER_CHAR = 3
    }
}
