@file:OptIn(InternalSocketApi::class, InternalIoApi::class, InternalBufferApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.LoopView
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameTooLargeException
import com.ditchoom.buffer.codec.ViewCodec
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ByteOut
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.decode.DecodePlace
import com.ditchoom.io.decode.DecodePolicy
import com.ditchoom.io.decode.FrameLook
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TooLarge
import com.ditchoom.sansio.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.nanoseconds

/**
 * A quick callback for each frame of a codec, with the connection's send side to reply on. It must not suspend or block: it
 * runs on the connection's own thread, in the pass that read the frame, when the frame is small enough for the thread's turn,
 * so a reply made with [TcpReply.trySend] leaves in that same pass, in one send for every reply of the pass. A frame too large
 * or too costly for the thread's turn (see [DecodePolicy]) is handed to a worker instead, where the same callback runs, in order.
 *
 * **[value] is borrowed.** The codec of a loop callback is a [ViewCodec]: [value] is a view over the connection's received bytes,
 * nothing copied, valid only until this returns, when the bytes are the connection's again. Use it inside the callback and copy
 * what must outlive it into memory you own. A read of a view after this returned throws [com.ditchoom.buffer.ViewGone], on
 * every platform. A codec that is not a [ViewCodec] never runs on the connection's thread: its frames are decoded and handed to
 * this callback on a worker.
 *
 * A callback that holds the thread longer than a turn is reported to the observer as [StepHeld] at [StepSite.LoopCallback].
 * What the callback throws ends the connection: it is reset, and its end is [End.Threw].
 */
fun interface TcpFrameCallback<T> {
    fun onFrame(
        value: T,
        reply: TcpReply,
    )

    /** The connection's reads ended, as [end] says; called once, last, on the thread that found out. */
    fun onEnd(end: End) {}
}

/**
 * Where a [TcpFrameCallback] replies: a reply is queued and goes out when the pass that called the callback ends, in one send
 * for all of them. Never suspends, never blocks; safe in a callback on any thread.
 */
interface TcpReply {
    /**
     * Queues all of [bytes] (read in place, never moved) or none: [Busy] ([BusyKind.Queue]) when the replies queued in this
     * pass or still going out leave no room for them, [TooLarge] for bytes that no pass takes whole.
     */
    fun trySend(bytes: ReadBuffer): Outcome<Unit>

    /**
     * Encodes [value] with [encoder] into the queue, all of it or none, with the answers of [trySend] of its bytes. The
     * encoder must state a size ([Encoder.wireSize] with a maximum): a value of unknown size is [TooLarge].
     */
    fun <V> trySend(
        value: V,
        encoder: Encoder<V>,
    ): Outcome<Unit>
}

/** What [receiveFrames] came to. */
sealed interface TcpReceiving {
    /** The callback is called for every frame from here on. */
    data object Receiving : TcpReceiving

    sealed interface NotReceiving : TcpReceiving {
        /** A read or another receiver has the connection: a connection has one reader at a time. */
        data object AlreadyReading : NotReceiving

        /** The connection gives no more, as [end] says. */
        data class Ended(
            val end: End,
        ) : NotReceiving
    }
}

/**
 * Receives this connection's frames of [codec] without suspending: each frame is decoded where its size and the codec's cost
 * class say (see [DecodePolicy]) and handed to [callback] with the connection's [TcpReply]. A frame the codec cannot decode,
 * or one over [maxFrameBytes], ends the connection.
 *
 * ```
 * connection.receiveFrames(PingCodec) { ping, reply -> reply.trySend(Pong(ping.n), PongCodec) }
 * ```
 *
 * On a connection that runs on its own loop (the JVM's default TCP) a small frame is decoded and answered on the loop's thread
 * with no hand-off to a worker; elsewhere, and for a large frame, a worker runs it. The callback's code is the same.
 * Safe from any thread, a main thread included: it never suspends.
 */
fun <T, C> TcpConnection.receiveFrames(
    codec: C,
    maxFrameBytes: ByteCount = this.maxFrameBytes,
    replyBytes: ByteCount = DEFAULT_REPLY_BYTES,
    callback: TcpFrameCallback<T>,
): TcpReceiving where C : Decoder<T>, C : FrameDetector {
    // Every socket's reads are a SocketReads: its injected memory and clock are the callback's, and what it counts is the observer's.
    val reads = (this as ByteIn).scopedReads as? SocketReads ?: error("receiveFrames needs a connection made by this library")
    val memory = reads.receiveMemory
    val clock = reads.receiveClock
    val feed =
        FrameFeed(
            decoder = codec,
            framing = codec,
            maxFrameBytes = maxFrameBytes,
            callback = callback,
            link = this,
            memory = memory,
            clock = clock,
            replyBytes = replyBytes,
            watch = { took, bound -> reads.loopCallbackHeld(took, bound) },
            sent = { count -> reads.repliesSent(count) },
            received = { bytes -> reads.counted(bytes) },
            failed = { thrown ->
                reads.threw(thrown)
                abort()
            },
        )
    return when (this) {
        is LoopReceivable -> installOnLoop(feed)
        else -> feed.runOnWorkers(this)
    }
}

/**
 * A connection that can run a [FrameFeed] on its own thread, with the pass's replies sent by [ReplyNow]. The JVM's seat does.
 */
@InternalSocketApi
interface LoopReceivable {
    /** Installs [receiver]: what [receiveFrames] answers. Never suspends; any thread. */
    fun installOnLoop(receiver: FrameFeed<*>): TcpReceiving

    /** Called by the connection to send bytes: the reply path of the loop's thread. */
    val replies: ReplyNow
}

/**
 * The loop thread's way to send without suspending: [sendNow] writes all of [bytes] at once when the socket takes them (answers
 * true) or else takes them on (answers false) and calls [done] when [bytes] may be reused.
 */
@InternalSocketApi
interface ReplyNow {
    fun sendNow(
        bytes: PlatformBuffer,
        done: Runnable,
    ): Boolean
}

/** The default room for a pass's replies. */
val DEFAULT_REPLY_BYTES: ByteCount = 16_384.bytes

/**
 * What a connection's frames go through: assembled from the chunks the connection's thread reads, decoded where the frame's
 * size and cost say, handed to the callback, with a pass's replies sent in one send. One per receive, made by [receiveFrames].
 *
 * Two places run it, and only one at a time: the connection's thread ([onChunk]), and a worker when a frame is too large for
 * the thread's turn. The hand-over is one atomic [stage]: the worker keeps the stage until it has caught up and holds no part of
 * a frame, and bytes that come meanwhile are queued for it, never decoded out of order.
 */
@OptIn(ExperimentalAtomicApi::class)
@InternalSocketApi
class FrameFeed<T>(
    private val decoder: Decoder<T>,
    private val framing: FrameDetector,
    private val maxFrameBytes: ByteCount,
    private val callback: TcpFrameCallback<T>,
    private val link: ByteOut,
    private val memory: BufferFactory,
    private val clock: Clock,
    replyBytes: ByteCount,
    private val watch: (took: kotlin.time.Duration, bound: kotlin.time.Duration) -> Unit,
    private val sent: (Long) -> Unit,
    private val received: (ReadBuffer) -> Unit,
    private val failed: (Throwable) -> Unit,
    private val policy: DecodePolicy = DecodePolicy.Measured,
    /** Where a frame too large for the connection's thread runs: its own scope, so a test can drive it on virtual time. */
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
) {
    private val bound = maxFrameBytes.toIntClamped()
    private val look = FrameLook()
    private val view = LoopView()
    private val reply = ReplyQueue(memory, replyBytes.toIntClamped())

    /** What the frame logic holds of a frame that has not all arrived: owned by whoever runs the feed. */
    private var carry: PlatformBuffer? = null

    private var sender: ReplyNow? = null

    /** What the connection runs when it is done with a pass's replies: one object, so a send allocates none. */
    private val replyDone = Runnable { reply.released() }
    private var resume: Runnable = Runnable {}

    /**
     * The connection's: [now] sends a pass's replies from its thread, and [resume] makes it read again after a worker
     * caught up. Set once, before the first chunk.
     */
    fun attach(
        now: ReplyNow,
        resume: Runnable,
    ) {
        sender = now
        this.resume = resume
    }

    private val stage = AtomicInt(LOOP)
    private val queued = Channel<PlatformBuffer>(Channel.UNLIMITED)
    private val queuedBytes = AtomicLong(0L)
    private val worker = AtomicBoolean(false)
    private val over = AtomicBoolean(false)
    private val inPass = AtomicInt(0)
    private val released = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val reported = AtomicInt(0)

    /** Whether the decoder may run on the connection's thread at all: only a view codec's value is safe to lend. */
    private val onLoopAllowed = decoder is ViewCodec<*>

    /**
     * The connection's thread: [chunk] has arrived. Everything the feed keeps of it is copied; [chunk] is the connection's
     * again when this returns. Answers whether to keep reading: false while a worker has a backlog.
     */
    fun onChunk(chunk: ReadBuffer): Boolean {
        inPass.store(1)
        try {
            if (over.load()) return false
            received(chunk)
            if (stage.load() != LOOP && enqueue(chunk)) return keepReading()
            try {
                if (assemble(chunk, onLoop = true) == Stopped.NeedsWorker) handOver()
            } catch (thrown: Throwable) {
                fail(thrown)
            }
            flushReplies()
            return !over.load() && keepReading()
        } finally {
            inPass.store(0)
            if (over.load()) releaseOnce()
        }
    }

    /** Whether the connection's thread reads on: not while a worker is that far behind; it is woken when the worker catches up. */
    private fun keepReading(): Boolean {
        if (queuedBytes.load() < backlogLimit()) return true
        paused.store(true)
        // The worker may have caught up between the check and the flag.
        return queuedBytes.load() < backlogLimit() && paused.compareAndSet(expectedValue = true, newValue = false)
    }

    /** The connection's reads ended, as [end] says: the callback is told once, and what the feed holds goes back. */
    fun onEnd(end: End) {
        if (!over.compareAndSet(expectedValue = false, newValue = true)) return
        try {
            callback.onEnd(end)
        } catch (_: Throwable) {
            // The link already ended: nothing more is told of what its end callback threw.
        }
        // A pass under way frees these as it returns; with none, nothing else will.
        if (inPass.load() == 0) releaseOnce()
    }

    private fun backlogLimit(): Long = maxFrameBytes.inWholeBytes * 2

    /** Runs the feed on a worker for good, over a connection that has no loop of its own to run it on. */
    fun runOnWorkers(source: ByteIn): TcpReceiving {
        stage.store(WORKER_ONLY)
        scope.launch {
            var end: End = End.PeerFinished
            while (!over.load()) {
                // The link keeps what a partial frame leaves unread, so a worker needs no carry of its own.
                val read =
                    source.read(com.ditchoom.io.Deadline.UntilClosed) {
                        try {
                            drain(unguarded(), onLoop = false)
                        } catch (thrown: Throwable) {
                            fail(thrown)
                        }
                    }
                var finished = false
                read.fold({ }, { why ->
                    end = if (why is End) why else End.PeerFinished
                    finished = true
                })
                flushOnWorker()
                if (finished) break
            }
            onEnd(end)
            releaseOnce()
        }
        return TcpReceiving.Receiving
    }

    private fun fail(thrown: Throwable) {
        if (over.compareAndSet(expectedValue = false, newValue = true)) {
            failed(thrown)
        }
    }

    // ---- the pass ----

    private enum class Stopped { Done, Partial, NeedsWorker }

    /**
     * Decodes and delivers every whole frame of what is held (the carry, then [chunk]); what is left of a frame is kept in
     * the carry. [onLoop] is whether this is the connection's thread, which stops at the first frame that does not belong there.
     */
    private fun assemble(
        chunk: ReadBuffer,
        onLoop: Boolean,
    ): Stopped {
        val held = carry
        if (held == null) {
            val stopped = drain(chunk, onLoop)
            if (stopped != Stopped.Done && chunk.remaining() > 0) carry = keep(chunk)
            return stopped
        }
        // A frame began in an earlier chunk: its bytes and this chunk's go together.
        val joined = join(held, chunk)
        carry = null
        val stopped = drain(joined, onLoop)
        if (joined.remaining() > 0) carry = joined else joined.freeIfNeeded()
        return stopped
    }

    private fun drain(
        held: ReadBuffer,
        onLoop: Boolean,
    ): Stopped {
        while (held.remaining() > 0) {
            val declared = look.declaredBytes(held, framing)
            if (declared < 0) return Stopped.Partial
            if (declared < 1 || declared > bound) throw FrameTooLargeException(declared, maxFrameBytes)
            if (onLoop && !belongsOnLoop(declared.toInt())) return Stopped.NeedsWorker
            if (declared > held.remaining()) return Stopped.Partial
            frame(held, declared.toInt(), onLoop)
        }
        return Stopped.Done
    }

    private fun belongsOnLoop(declared: Int): Boolean = onLoopAllowed && policy.place(decoder, declared) == DecodePlace.Loop

    private fun frame(
        held: ReadBuffer,
        size: Int,
        onLoop: Boolean,
    ) {
        val start = held.position()
        val limit = held.limit()
        val began = if (onLoop) clock.now().raw else 0L
        held.setLimit(start + size)
        view.lend(held)
        try {
            val value =
                try {
                    // A codec that decoded to the view itself gets this frame's slice: the view is lent again next frame.
                    @Suppress("UNCHECKED_CAST")
                    view.valueOf(decoder.decode(view, DecodeContext.Empty)) as T
                } finally {
                    held.setLimit(limit)
                    held.position(start + size)
                }
            callback.onFrame(value, reply)
        } finally {
            view.end()
        }
        if (onLoop) {
            val took = clock.now().raw - began
            if (took > policy.turnBudgetNanos) overran(took)
        }
    }

    private fun overran(tookNanos: Long) {
        // The first few of a connection are told; a callback that is slow every time is not a thousand facts.
        if (reported.fetchAndAdd(1) < MAX_REPORTS) watch(tookNanos.nanoseconds, policy.turnBudgetNanos.nanoseconds)
    }

    // ---- the carry ----

    private fun keep(rest: ReadBuffer): PlatformBuffer {
        val own = memory.allocate(maxOf(rest.remaining(), MIN_CARRY).bytes)
        own.write(rest)
        own.resetForRead()
        return own
    }

    private fun join(
        held: PlatformBuffer,
        chunk: ReadBuffer,
    ): PlatformBuffer {
        val need = held.remaining() + chunk.remaining()
        val whole =
            if (held.limit() + chunk.remaining() <= held.capacity && held.position() == 0) {
                held.also { it.setLimit(it.limit() + chunk.remaining()) }
            } else {
                memory.allocate(maxOf(need, MIN_CARRY).bytes)
            }
        if (whole === held) {
            val at = held.limit() - chunk.remaining()
            held.position(at)
            held.write(chunk)
            held.position(0)
            return held
        }
        whole.write(held)
        whole.write(chunk)
        whole.resetForRead()
        held.freeIfNeeded()
        return whole
    }

    // ---- the worker ----

    /** Copies [chunk] for the worker; false when the worker caught up and the stage went back to the loop. */
    private fun enqueue(chunk: ReadBuffer): Boolean {
        while (true) {
            val seen = stage.load()
            if (seen == LOOP) return false
            if (stage.compareAndSet(seen, seen + 1)) break
        }
        val own = memory.allocate(chunk.remaining().bytes)
        own.write(chunk)
        own.resetForRead()
        queuedBytes.addAndFetch(own.remaining().toLong())
        queued.trySend(own)
        wakeWorker()
        return true
    }

    /** The connection's thread met a frame it must not run: the rest goes to the worker, which takes the stage. */
    private fun handOver() {
        val rest = carry
        carry = null
        stage.store(WORKER)
        if (rest != null) {
            queuedBytes.addAndFetch(rest.remaining().toLong())
            stage.addAndFetch(1)
            queued.trySend(rest)
        }
        wakeWorker()
    }

    private fun wakeWorker() {
        if (!worker.compareAndSet(expectedValue = false, newValue = true)) return
        scope.launch { work() }
    }

    private suspend fun work() {
        while (true) {
            val next = queued.tryReceive().getOrNull()
            if (next == null) {
                worker.store(false)
                if (queued.isEmpty || !worker.compareAndSet(expectedValue = false, newValue = true)) {
                    // Nothing waits: if the feed holds no part of a frame the stage goes back to the connection's thread.
                    if (carry == null) stage.compareAndSet(WORKER, LOOP)
                    if (over.load()) releaseOnce()
                    return
                }
                continue
            }
            queuedBytes.addAndFetch(-next.remaining().toLong())
            inPass.store(1)
            try {
                if (!over.load()) assemble(next, onLoop = false)
            } catch (thrown: Throwable) {
                fail(thrown)
            } finally {
                next.freeIfNeeded()
                stage.addAndFetch(-1)
            }
            try {
                if (!over.load()) flushOnWorker()
            } finally {
                inPass.store(0)
                if (over.load()) releaseOnce()
            }
            if (paused.load() &&
                queuedBytes.load() < backlogLimit() &&
                paused.compareAndSet(expectedValue = true, newValue = false)
            ) {
                resume.run()
            }
        }
    }

    // ---- replies ----

    /** The connection's thread: what the pass queued leaves in one send, as the socket takes it. */
    private fun flushReplies() {
        val out = reply.takeOwed() ?: return
        sent(out.remaining().toLong())
        val port = sender
        if (port == null || port.sendNow(out, replyDone)) reply.released()
    }

    private suspend fun flushOnWorker() {
        val out = reply.takeOwed() ?: return
        sent(out.remaining().toLong())
        try {
            link.write(out)
        } finally {
            reply.released()
        }
    }

    private fun releaseOnce() {
        if (released.compareAndSet(expectedValue = false, newValue = true)) release()
    }

    private fun release() {
        carry?.freeIfNeeded()
        carry = null
        while (true) queued.tryReceive().getOrNull()?.freeIfNeeded() ?: break
        reply.free()
    }

    private companion object {
        const val LOOP = 0
        const val WORKER = 1
        const val WORKER_ONLY = -1
        const val MIN_CARRY = 4_096
        const val MAX_REPORTS = 32
    }
}

/**
 * A pass's replies, packed into one buffer made from the injected factory the first time one is queued. The buffer is the
 * connection thread's while it is filled, and the socket's from [takeOwed] until [released].
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ReplyQueue(
    private val memory: BufferFactory,
    private val capacity: Int,
) : TcpReply {
    private var buffer: PlatformBuffer? = null
    private val sending = AtomicBoolean(false)

    override fun trySend(bytes: ReadBuffer): Outcome<Unit> {
        val size = bytes.remaining()
        if (size > capacity) return Outcome.failed(TooLarge(size.toLong(), capacity.toLong()))
        val room = roomFor(size) ?: return BUSY
        room.write(bytes, bytes.position(), size)
        return Outcome.Ok
    }

    @Suppress("UNCHECKED_CAST")
    override fun <V> trySend(
        value: V,
        encoder: Encoder<V>,
    ): Outcome<Unit> {
        val range = encoder.wireSize(value, EncodeContext.Empty)
        val max =
            range.fold(
                exact = { it.inWholeBytes },
                atLeast = { _, _ -> -1L },
                atMost = { most, _ -> most.inWholeBytes },
                between = { _, most, _ -> most.inWholeBytes },
            )
        if (max < 0 || max > capacity) return Outcome.failed(TooLarge(if (max < 0) range.min.inWholeBytes else max, capacity.toLong()))
        val room = roomFor(max.toInt()) ?: return BUSY
        encoder.encode(room, value, EncodeContext.Empty)
        return Outcome.Ok
    }

    /** The buffer to write [size] more bytes into, or null while the socket still has the last pass's or the queue is full. */
    private fun roomFor(size: Int): PlatformBuffer? {
        if (sending.load()) return null
        val own = buffer ?: memory.allocate(capacity.bytes).also { buffer = it }
        return if (own.remaining() >= size) own else null
    }

    /** The replies queued, ready to send, or null when there are none. */
    fun takeOwed(): PlatformBuffer? {
        // While the socket still has the last ones, the buffer is the socket's: its position is how far the send got.
        if (sending.load()) return null
        val own = buffer ?: return null
        if (own.position() == 0) return null
        own.resetForRead()
        sending.store(true)
        return own
    }

    /** The socket is done with what [takeOwed] gave: the queue starts again. */
    fun released() {
        val own = buffer ?: return
        own.resetForWrite()
        sending.store(false)
    }

    fun free() {
        buffer?.freeIfNeeded()
        buffer = null
    }

    private companion object {
        val BUSY: Outcome<Unit> = Outcome.failed(Busy(BusyKind.Queue))
    }
}
