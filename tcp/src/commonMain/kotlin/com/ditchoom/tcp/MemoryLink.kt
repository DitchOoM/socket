@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeText
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.LocalStall
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.io.chunk.erased
import com.ditchoom.io.within
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ScopedReads
import com.ditchoom.transport.ScopedSends
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.askedClose
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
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
    private val clock: Clock = MonotonicClock,
    /** Where a value too large for a run is encoded: the test's dispatcher under a simulation, so its time does not pass while a real thread works. */
    worker: CoroutineDispatcher = Dispatchers.Default,
    /** What the link's reads and sends take their memory from: the connection's config's factory, which is how a watched connection's memory is counted. */
    memory: BufferFactory = BufferPool.io,
    /**
     * Told once this side's graceful [close] has really ended the link, after every message it had queued has been handed to [onSent]: a test
     * network ends the stream for the peer then, so the peer reads those bytes before the end. A reset ([abort]) does not tell it.
     */
    private val onClosedGracefully: () -> Unit = {},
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

    @Suppress("UNDELIVERED_ELEMENT") // A hold has no bytes, and nobody waits in a receive: [resumeReads] only looks.
    private val holds = Channel<Step.Hold>(Channel.UNLIMITED)

    /** The hold the reader has reached and not yet passed. */
    private var holding: Step.Hold? = null
    private val ends = Channel<Outcome<ReadBuffer, TransferFailed>>(Channel.UNLIMITED)

    /** What was sent, newest first: a send adds one node and copies nothing of the sends before it (a list that grew by copying cost a send more with every one). */
    private sealed interface Sent {
        data object Nothing : Sent

        class One(
            val bytes: ReadBuffer,
            val before: Sent,
        ) : Sent
    }

    private val outgoing = AtomicReference<Sent>(Sent.Nothing)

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
    private val peerGone = AtomicReference<TransportException?>(null)

    private val reads = Reads()

    @InternalSocketApi
    val linkReads = TcpReads(reads, Leases, maxFrameBytes, clock, memory)

    val scopedReads: ScopedReads get() = linkReads
    private val writes = Writes()

    val scopedSends: ChunkedSends = ScopedSends(writes, linkReads, worker = worker) { memory }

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
    fun reset() = ends(Outcome.failed(LinkFailures.peerReset), TransportException(TransportFailure.Closed.ConnectionReset()))

    /**
     * After what was enqueued, the link is lost for [kind], any [LossKind]: reads and sends end with [com.ditchoom.outcome.End.Lost].
     * Enqueue part of a message first for a loss in the middle of it.
     */
    fun lose(kind: LossKind) {
        val thrown: TransportException =
            when (kind) {
                LossKind.EndUnconfirmed -> TransportException(TransportFailure.Closed.EndUnconfirmed)
                else -> TransportException(TransportFailure.Closed.LinkLost(kind))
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
            val chunks = ArrayList<ReadBuffer>()
            var node = outgoing.load()
            while (node is Sent.One) {
                chunks += node.bytes
                node = node.before
            }
            chunks.reverse()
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
        if (now is Sends.Free) sends.compareAndSet(now, Sends.Stalled(CompletableDeferred(), AtomicInt(afterBytes.toIntClamped()))).let { }
    }

    /** Sends the stall held go on, and later ones are not held. */
    fun resumeSends() {
        val now = sends.exchange(Sends.Free)
        if (now is Sends.Stalled) now.resumed.complete(Unit)
    }

    /** Our direction ends, as a FIN does: sends fail from now on, and reads go on. */
    fun finishSends() {
        peerGone.compareAndSet(null, TransportException(ClosedFault.Closed)).let { }
    }

    /** This side closes the link: reads and sends answer it. The ask is told to the observer first, as every transport's close tells it. */
    fun close() {
        // What is queued leaves first, in the background; then the link closes.
        if (scopedSends.closeAfterFlush(Deadline.UntilClosed, owed = { linkReads.askedClose(CloseWaits.OwedWrites) }) {
                closeNow()
                onClosedGracefully()
            }
        ) {
            return
        }
        linkReads.askedClose(CloseWaits.Nothing)
        closeNow()
        onClosedGracefully()
    }

    /** This side resets the link, as a reset does: what is owed is dropped, and the ask is told to the observer as waiting for nothing. */
    fun abort() {
        linkReads.askedClose(CloseWaits.Immediate)
        closeNow()
    }

    private fun closeNow() {
        linkReads.close()
        // What every link's read does when this side closes it.
        val closed = TransportException(ClosedFault.Closed)
        arrivals.close(closed)
        peerGone.compareAndSet(null, closed).let { }
        while (true) (holds.tryReceive().getOrNull() ?: break).gate.complete(Unit)
        resumeSends()
        // Writes were built in the link's staging memory: it ends with the link, as every socket's does (linear memory is never collected).
        scopedSends.close()
    }

    private fun ends(
        end: Outcome<ReadBuffer, TransferFailed>,
        gone: TransportException?,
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
            val answer: Any =
                clock.within<Any>(deadline, { ReadTimedOut }) {
                    while (true) {
                        holding?.let {
                            it.gate.await()
                            holding = null
                        }
                        val result = arrivals.receiveCatching()
                        val step = result.getOrNull()
                        if (step is Step.Hold) holding = step else return@within result
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("unreachable")
                }
            val timedOut = answer === ReadTimedOut
            val late = if (timedOut) late() else ReadBuffer.EMPTY_BUFFER
            return when {
                late.hasRemaining() -> late
                timedOut -> throw TransportException(TransportFailure.Timeout.Read(deadline, LocalStall.Unsupported))
                else -> {
                    @Suppress("UNCHECKED_CAST")
                    val got = answer as ChannelResult<Step>
                    when {
                        got.exceptionOrNull() is TransportException -> throw got.exceptionOrNull()!!
                        got.isClosed -> ends.receive().also { ends.trySend(it) }.erased()
                        else -> (got.getOrThrow() as Step.Chunk).bytes
                    }
                }
            }
        }

        override fun late(): ReadBuffer = undelivered.also { undelivered = ReadBuffer.EMPTY_BUFFER }
    }

    private inner class Writes : WriteRoute {
        override val clock: Clock get() = this@MemoryLink.clock
        private val inOrder = OrderedWrites(this@MemoryLink.clock, ::take, ::takeAll)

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

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) = takeAll(buffers, deadline)

        /** One message, so one buffer: what is sent of it while the sends stall is a part of it. */
        private suspend fun takeAll(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) {
            val whole = BufferFactory.managed().allocate(buffers.sumOf { it.remaining() }.bytes)
            for (buffer in buffers) whole.write(buffer)
            whole.resetForRead()
            take(whole, deadline)
        }

        suspend fun take(
            bytes: ReadBuffer,
            deadline: Duration,
        ) {
            val held = sends.load()
            if (held is Sends.Stalled) {
                val first = minOf(held.allowance.exchange(0), bytes.remaining())
                recordFirst(bytes, first)
                if (!clock.within(deadline, { false }) {
                        held.resumed.await()
                        true
                    }
                ) {
                    throw TransportException(TransportFailure.Timeout.Write(deadline, LocalStall.Unsupported, first.toLong()))
                }
            }
            peerGone.load()?.let { throw it }
            record(bytes)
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
            if (outgoing.compareAndSet(was, Sent.One(copy, was))) break
        }
        onSent(copy)
    }

    private object ReadTimedOut

    private companion object {
        const val MOST_UTF8_PER_CHAR = 3
    }
}
