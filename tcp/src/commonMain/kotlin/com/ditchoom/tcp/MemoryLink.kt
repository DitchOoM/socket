@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.LocalStall
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.WriteResult
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.io.chunk.erased
import com.ditchoom.io.chunk.outcomeOf
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.SocketException
import com.ditchoom.transport.SocketTimeoutException
import com.ditchoom.transport.TimeoutContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * A link of ordered bytes held in memory, behind the same [ScopedReads] and [ScopedSends] a socket has: only the bytes are
 * made up. What the peer sends is what is [enqueue]d, one call a chunk; what this side sends is [sent]. Nothing here has a
 * clock or a thread: a wait follows the coroutine scheduler it runs on. `:testkit`'s `FakeTcpConnection` is this
 * behind a [TcpConnection].
 */
@InternalSocketApi
@OptIn(ExperimentalAtomicApi::class)
class MemoryLink(
    /** The most unread bytes a read keeps, and the largest message `receive` takes by default. */
    val maxFrameBytes: ByteCount = DEFAULT_MAX_FRAME_BYTES,
    /** Told of each send as it is made, in order: a copy the callee keeps, which is how a test network carries bytes to a peer. */
    private val onSent: (ReadBuffer) -> Unit = {},
    /** The clock a read's deadline is measured on: the process's, unless a test's virtual time drives it. */
    clock: Clock = MonotonicClock,
) {
    /** What the peer's side does, in the order the test scripted it. */
    private sealed interface Step {
        class Chunk(
            val bytes: ReadBuffer,
        ) : Step

        /** Nothing after this arrives until [gate] is done. */
        class Hold(
            val gate: CompletableDeferred<Unit>,
        ) : Step
    }

    private var undelivered: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    private val arrivals = Channel<Step>(Channel.UNLIMITED) { if (it is Step.Chunk) undelivered = it.bytes }
    private val holds = Channel<Step.Hold>(Channel.UNLIMITED)

    /** The hold the reader has reached and not yet passed. */
    private var holding: Step.Hold? = null
    private val ends = Channel<Outcome<ReadBuffer>>(Channel.UNLIMITED)
    private val outgoing = AtomicReference<List<ReadBuffer>>(emptyList())

    /** How sends go: at once, or after [stallSends] only once [resumeSends]. */
    private sealed interface Sends {
        data object Free : Sends

        class Stalled(
            val resumed: CompletableDeferred<Unit>,
            /** Bytes the next sends get through before they wait. */
            val allowance: AtomicInt,
        ) : Sends
    }

    private val sends = AtomicReference<Sends>(Sends.Free)
    private val peerGone = AtomicReference<SocketException?>(null)

    private val reads = Reads()

    @InternalSocketApi
    val linkReads = ScopedReads(reads, Leases, maxFrameBytes, clock)

    val scopedReads: ScopedReads get() = linkReads
    private val writes = Writes()

    val scopedSends: ScopedSends = ScopedSends(writes, linkReads)

    // The chunks are heap memory: a test double has no use for native memory, and wasm's linear memory (which a native buffer
    // takes there) is not garbage collected, so nothing here would ever give it back.

    /** What the peer sends next, as one chunk. [bytes] are copied: the caller keeps them. */
    fun enqueue(bytes: ReadBuffer) {
        val copy = BufferFactory.managed().allocate(bytes.remaining().bytes)
        val at = bytes.position()
        copy.write(bytes)
        bytes.position(at)
        copy.resetForRead()
        arrivals.trySend(Step.Chunk(copy))
    }

    /** What the peer sends next, as one chunk: [text] in UTF-8. */
    fun enqueue(text: String) {
        val bytes = BufferFactory.managed().allocate((text.length * MOST_UTF8_PER_CHAR).bytes)
        bytes.writeText(text)
        bytes.resetForRead()
        arrivals.trySend(Step.Chunk(bytes))
    }

    /** After what was enqueued, the peer finishes: [com.ditchoom.outcome.End.PeerFinished]. */
    fun finish() = ends(Outcome.failed(End.PeerFinished), null)

    /** After what was enqueued, the peer resets: [com.ditchoom.outcome.End.PeerReset]. Sends fail from then on. */
    fun reset() = ends(Outcome.failed(LinkFailures.peerReset), SocketClosedException.ConnectionReset("The peer reset the connection."))

    /**
     * After what was enqueued, the link is lost for [kind], any [LossKind]: reads and sends end with [com.ditchoom.outcome.End.Lost].
     * Enqueue part of a message first for a loss in the middle of it.
     */
    fun lose(kind: LossKind) {
        val thrown: SocketException =
            when (kind) {
                LossKind.EndUnconfirmed -> SocketClosedException.EndUnconfirmed()
                else -> LinkLost(kind)
            }
        peerGone.store(thrown)
        arrivals.close(thrown)
        resumeSends()
    }

    /** After what was enqueued, nothing arrives until [resumeReads]: a read waits, so its deadline passes. Later bytes still come. */
    fun stallReads() {
        val hold = Step.Hold(CompletableDeferred())
        holds.trySend(hold)
        arrivals.trySend(hold)
    }

    /** The oldest stall ends. */
    fun resumeReads() {
        holds
            .tryReceive()
            .getOrNull()
            ?.gate
            ?.complete(Unit)
    }

    /** Everything sent so far, as one new buffer to read: asking again gives the same bytes again. */
    val sent: ReadBuffer
        get() {
            val chunks = outgoing.load()
            val all = BufferFactory.managed().allocate((chunks.sumOf { it.remaining() }).bytes)
            for (chunk in chunks) {
                val at = chunk.position()
                all.write(chunk)
                chunk.position(at)
            }
            all.resetForRead()
            return all
        }

    /**
     * Sends wait from now on, until [resumeSends] or their deadline, which fails the send as on a socket: part of it, the first
     * [afterBytes], has gone then.
     */
    fun stallSends(afterBytes: ByteCount = ByteCount.ZERO) {
        val now = sends.load()
        if (now is Sends.Free) sends.compareAndSet(now, Sends.Stalled(CompletableDeferred(), AtomicInt(afterBytes.toIntClamped())))
    }

    /** Sends the stall held go on, and later ones are not held. */
    fun resumeSends() {
        val now = sends.exchange(Sends.Free)
        if (now is Sends.Stalled) now.resumed.complete(Unit)
    }

    /** This side closes the link: reads and sends answer it. */
    fun close() {
        // Codec writes still owed leave first, in the background; then the link closes.
        if (scopedSends.closeAfterFlush(Deadline.UntilClosed) { closeNow() }) return
        closeNow()
    }

    private fun closeNow() {
        linkReads.close()
        // What every link's read does when this side closes it.
        val closed = SocketClosedException.General("The link is closed.")
        arrivals.close(closed)
        peerGone.compareAndSet(null, closed)
        while (true) (holds.tryReceive().getOrNull() ?: break).gate.complete(Unit)
        resumeSends()
    }

    /** The deprecated owned read, over the same bytes. */
    suspend fun read(deadline: Duration): Outcome<ReadBuffer> =
        linkReads.owned {
            try {
                outcomeOf(reads.next(deadline)).also { read -> read.fold({ linkReads.counted(it) }, {}) }
            } catch (cancelled: CancellationException) {
                val late = reads.late()
                if (late.hasRemaining()) linkReads.keep(late)
                throw cancelled
            }
        }

    /** The deprecated owned write, over the same sink. */
    suspend fun write(
        bytes: ReadBuffer,
        deadline: Duration,
    ): WriteResult = writes.take(bytes, deadline)

    private fun ends(
        end: Outcome<ReadBuffer>,
        gone: SocketException?,
    ) {
        if (gone != null) peerGone.store(gone).also { resumeSends() }
        ends.trySend(end)
        arrivals.close()
    }

    private inner class Reads : ChunkReads {
        override fun now(): Any {
            while (true) {
                val held = holding
                if (held != null) {
                    if (!held.gate.isCompleted) return NotNow
                    holding = null
                }
                when (val step = arrivals.tryReceive().getOrNull() ?: return NotNow) {
                    is Step.Chunk -> return step.bytes
                    is Step.Hold -> holding = step
                }
            }
        }

        override suspend fun next(deadline: Duration): Any {
            val got =
                withTimeoutOrNull<ChannelResult<Step>>(deadline) {
                    while (true) {
                        holding?.let {
                            it.gate.await()
                            holding = null
                        }
                        val result = arrivals.receiveCatching()
                        val step = result.getOrNull()
                        if (step is Step.Hold) holding = step else return@withTimeoutOrNull result
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("unreachable")
                }
            val late = if (got == null) late() else ReadBuffer.EMPTY_BUFFER
            return when {
                late.hasRemaining() -> late
                got == null -> throw SocketTimeoutException(TimeoutContext.Read(deadline), LocalStall.Unsupported)
                got.exceptionOrNull() is SocketException -> throw got.exceptionOrNull()!!
                got.isClosed -> ends.receive().also { ends.trySend(it) }.erased()
                else -> (got.getOrThrow() as Step.Chunk).bytes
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
        ): WriteResult {
            val count = bytes.remaining()
            val held = sends.load()
            if (held is Sends.Stalled) {
                recordFirst(bytes, held.allowance.exchange(0))
                if (withTimeoutOrNull(deadline) { held.resumed.await() } == null) {
                    throw SocketTimeoutException(TimeoutContext.Write(deadline), LocalStall.Unsupported)
                }
            }
            peerGone.load()?.let { throw it }
            record(bytes)
            return WriteResult.Wrote.of(count, 0)
        }
    }

    /** The first [most] bytes of [bytes] are sent; the rest wait. */
    private fun recordFirst(
        bytes: ReadBuffer,
        most: Int,
    ) {
        val first = minOf(most, bytes.remaining())
        if (first <= 0) return
        val limit = bytes.limit()
        bytes.setLimit(bytes.position() + first)
        record(bytes)
        bytes.setLimit(limit)
    }

    private fun record(bytes: ReadBuffer) {
        val copy: PlatformBuffer = BufferFactory.managed().allocate(bytes.remaining().bytes)
        copy.write(bytes)
        copy.resetForRead()
        while (true) {
            val was = outgoing.load()
            if (outgoing.compareAndSet(was, was + copy)) break
        }
        onSent(copy)
    }

    private companion object {
        const val MOST_UTF8_PER_CHAR = 3
    }
}

/** The link was lost for [kind], a reason a link itself can give; what a test's [MemoryLink.lose] makes. */
internal class LinkLost(
    val kind: LossKind,
) : SocketException("The link was lost: $kind")
