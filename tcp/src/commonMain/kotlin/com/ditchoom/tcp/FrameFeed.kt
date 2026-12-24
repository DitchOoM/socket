@file:OptIn(InternalSocketApi::class, InternalIoApi::class, InternalBufferApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.LoopView
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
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
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.asEnd
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SlowStep
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.time.Duration.Companion.nanoseconds

/**
 * What a connection's frames go through: assembled from the chunks the connection's thread reads, decoded where the frame's
 * size and cost say, handed to the [handler], with a pass's replies sent in one send. One per receive, made by [receiveFrames].
 *
 * Two places run it, and only one at a time: the connection's thread ([onChunk]), and a worker when a frame is too large for
 * the thread's turn, or when a [TcpFrameHandler] suspended. The hand-over is one atomic [stage]: the worker keeps the stage until
 * it has caught up and holds no part of a frame, and bytes that come meanwhile are queued for it, never decoded out of order.
 *
 * A handler starts on the connection's thread with this feed's one [finished] continuation as its completion: when it returns
 * without suspending nothing is allocated for it (see `docs/design` suspend-handler-on-loop). When it suspends, the frame's
 * bytes stay where they are ([Parked]): the chunk is kept from the connection ([ChunkUse.Kept]) or the carry is, reading stops,
 * and [finished] hands the rest of the bytes to a worker; the connection reads again when the worker caught up.
 */
@OptIn(ExperimentalAtomicApi::class)
@InternalSocketApi
class FrameFeed<T>(
    private val decoder: Decoder<T>,
    private val framing: FrameDetector,
    private val maxFrameBytes: ByteCount,
    private val handler: TcpFrameHandler<T>,
    private val link: ByteOut,
    private val memory: BufferFactory,
    private val clock: Clock,
    replyCap: ByteCount,
    /** Past how many nanoseconds on the connection's thread a frame's callback or handler is reported ([SlowStep]). */
    private val heldBoundNanos: Long,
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
    private val reply = ReplyQueue(memory, replyCap.toIntClamped())

    /** What the frame logic holds of a frame that has not all arrived: owned by whoever runs the feed. */
    private var carry: PlatformBuffer? = null

    private var port: FeedPort? = null

    /** What the connection runs when it is done with a pass's replies: one object, so a send allocates none. */
    private val replyDone = Runnable { reply.released() }

    /** The connection's side (see [FeedPort]): set once, before the first chunk. Without one, everything runs on workers. */
    fun attach(port: FeedPort) {
        this.port = port
    }

    private fun resumeReading() = port?.resumeReading()

    private fun onLoopThread(): Boolean = port?.onLoopThread() == true

    private val stage = AtomicInt(LOOP)

    @Suppress("UNDELIVERED_ELEMENT") // Nobody waits in a receive, and [release] frees what is left.
    private val queued = Channel<PlatformBuffer>(Channel.UNLIMITED)
    private val queuedBytes = AtomicLong(0L)
    private val worker = AtomicBoolean(false)
    private val over = AtomicBoolean(false)

    /** Whether the handler was told its end: the one thing [fail] does not decide, so a throw of the handler still ends with its [onEnd]. */
    private val told = AtomicBoolean(false)
    private val inPass = AtomicInt(0)
    private val released = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val reported = AtomicInt(0)

    /** The bytes the reply buffer holds room for now (0 while it has none): it follows what the replies need, within the cap. */
    val replyBufferBytes: Int get() = reply.bufferBytes

    /** Whether the decoder may run on the connection's thread at all: only a view codec's value is safe to lend. */
    private val onLoopAllowed = decoder is ViewCodec<*>

    // ---- a handler that may suspend ----

    /** The frame a handler is being started with: set and cleared around the start, on the connection's thread. */
    private var current: Any? = null

    /** Whether the code running now is on the connection's thread, inside [onChunk]: where a reply that needs room is sent from. */
    private var onLoopNow = false

    /** Where a suspended handler's bytes are until it returns. */
    private var parked: Parked = Parked.Nothing

    private val afterThePass = ResumeWhereItCompletes()

    /** The feed's one completion for every handler started on the connection's thread: resumed only by one that suspended. */
    private val finished =
        object : Continuation<Unit> {
            override val context: CoroutineContext = scope.coroutineContext + afterThePass

            override fun resumeWith(result: Result<Unit>) = handlerFinished(result)
        }

    /** Whether the connection's thread is inside [onChunk]: a suspended handler's resumption waits until it is not. */
    private val loopPass = AtomicBoolean(false)

    /** A resumption of a suspended handler that came while the connection's thread was still in the pass. */
    private val deferred = AtomicReference<Runnable?>(null)

    /** Whether the resumption held in [deferred] came from the connection's own thread. */
    private val deferredFromLoop = AtomicBoolean(false)

    /** Where work that does not belong on the connection's thread runs: the scope's own dispatcher. */
    private val workers: CoroutineDispatcher =
        scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher ?: Dispatchers.Default

    /**
     * The dispatcher of a suspended handler, and of what follows it: it continues where the operation it awaited completed. A
     * resumption that comes from the connection's own thread (our own I/O, a timer, another link on the same loop) runs on that
     * thread, in a turn of its own; one from any other thread (a database driver, another pool) runs on a worker. One check, nothing
     * allocated for a handler that never suspends.
     *
     * A resumption that comes while the connection's thread is still in the pass the handler suspended in (the pass parks the
     * frame's bytes and sends the pass's replies) is held until the pass ended, so a resumed handler never runs beside the pass
     * and finds its bytes parked.
     */
    private inner class ResumeWhereItCompletes : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            val here = onLoopThread()
            if (!loopPass.load()) return route(here, context, block)
            deferredFromLoop.store(here)
            deferred.store(block)
            // The pass may have ended between the check and the store: whoever takes the block dispatches it.
            if (!loopPass.load()) deferred.exchange(null)?.let { route(here, context, it) }
        }

        private fun route(
            fromLoop: Boolean,
            context: CoroutineContext,
            block: Runnable,
        ) {
            val to = port
            if (fromLoop && to != null) to.runOnLoop(timed(block)) else workers.dispatch(context, block)
        }

        /** The connection's thread, as its pass ends: a resumption that waited for it goes on. */
        fun passEnded() {
            deferred.exchange(null)?.let { route(deferredFromLoop.load(), finished.context, it) }
        }
    }

    /** [block], run on the connection's thread: the time it holds the thread is measured against the same bound as a frame's. */
    private fun timed(block: Runnable): Runnable =
        Runnable {
            val began = clock.now().raw
            try {
                block.run()
            } finally {
                val took = clock.now().raw - began
                if (took > heldBoundNanos) overran(took)
            }
        }

    /** The start of the handler for [current]: a reference to a function that tail-calls the handler, made once. */
    private val start: suspend FrameFeed<T>.() -> Unit = FrameFeed<T>::handleCurrent

    @Suppress("UNCHECKED_CAST")
    private suspend fun handleCurrent() = handler.onFrame(current as T, reply)

    init {
        reply.route =
            object : ReplyRoute {
                override suspend fun sendQueued() = if (onLoopNow) flushReplies() else flushOnWorker()

                override suspend fun writeLarge(
                    queued: PlatformBuffer?,
                    bytes: ReadBuffer,
                ) = writeBig(queued, bytes)
            }
    }

    /**
     * The connection's thread: [chunk] has arrived. What the feed keeps of it is copied, unless a handler suspended while reading
     * it ([ChunkUse.Kept]); otherwise [chunk] is the connection's again when this returns.
     */
    fun onChunk(chunk: PlatformBuffer): ChunkUse {
        inPass.store(1)
        loopPass.store(true)
        var holding = false
        try {
            if (over.load()) return ChunkUse.Pause
            received(chunk)
            if (stage.load() != LOOP && enqueue(chunk)) return if (keepReading()) ChunkUse.Read else ChunkUse.Pause
            onLoopNow = true
            val stopped =
                try {
                    assemble(chunk)
                } catch (thrown: Throwable) {
                    fail(thrown)
                    Stopped.Done
                } finally {
                    onLoopNow = false
                }
            when (stopped) {
                Stopped.NeedsWorker -> handOver()
                Stopped.Suspended -> {
                    // From here the worker has the stage: a chunk that still comes is queued for it, behind the parked bytes.
                    stage.store(WORKER)
                    worker.store(true)
                    paused.store(true)
                    // The pass's earlier replies leave now; the handler's own go when it is done.
                    flushReplies()
                    holding = true
                    return if (parked is Parked.InChunk) ChunkUse.Kept else ChunkUse.Pause
                }
                Stopped.Done, Stopped.Partial -> Unit
            }
            flushReplies()
            return if (!over.load() && keepReading()) ChunkUse.Read else ChunkUse.Pause
        } finally {
            // A suspended handler's pass is not over: what the feed holds stays until it returned.
            if (!holding) {
                inPass.store(0)
                if (over.load()) releaseOnce()
            }
            loopPass.store(false)
            if (deferred.load() != null) afterThePass.passEnded()
        }
    }

    /** Whether the connection's thread reads on: not while a worker is that far behind; it is woken when the worker catches up. */
    private fun keepReading(): Boolean {
        if (queuedBytes.load() < backlogLimit()) return true
        paused.store(true)
        // The worker may have caught up between the check and the flag.
        return queuedBytes.load() < backlogLimit() && paused.compareAndSet(expectedValue = true, newValue = false)
    }

    /**
     * The connection's reads ended, as [end] says: a suspended handler is cancelled, the handler is told once, what the feed holds goes back.
     * A feed that [fail]ed already told its handler [End.Threw], and a later end is not told again.
     */
    fun onEnd(end: End) {
        if (over.compareAndSet(expectedValue = false, newValue = true)) scope.cancel()
        tell(end)
    }

    /** The handler's [TcpFrameHandler.onEnd], once, whichever way the feed ended first. */
    private fun tell(end: End) {
        if (!told.compareAndSet(expectedValue = false, newValue = true)) return
        try {
            handler.onEnd(end)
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
                            drainOnWorker(unguarded())
                        } catch (thrown: Throwable) {
                            fail(thrown)
                        }
                    }
                var finished = false
                read.fold({ }, { why ->
                    end = why.asEnd()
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
            scope.cancel()
            // "Called once, last": a handler that threw is told how its connection ends, before the end the connection's own reset brings.
            tell(End.Threw(thrown))
            failed(thrown)
        }
    }

    // ---- the pass, on the connection's thread ----

    private enum class Stopped { Done, Partial, NeedsWorker, Suspended }

    /**
     * Decodes and delivers every whole frame of what is held (the carry, then [chunk]); what is left of a frame is kept in
     * the carry. Stops at the first frame that does not belong on the connection's thread, or at a handler that suspended.
     */
    private fun assemble(chunk: PlatformBuffer): Stopped {
        val held = carry
        if (held == null) {
            val stopped = drain(chunk)
            if (stopped == Stopped.Suspended) {
                // The handler reads the chunk itself: kept as it is, the frames after it are read from it later.
                parked = Parked.InChunk(chunk)
            } else if (stopped != Stopped.Done && chunk.remaining() > 0) {
                carry = keep(chunk)
            }
            return stopped
        }
        // A frame began in an earlier chunk: its bytes and this chunk's go together.
        val joined = join(held, chunk)
        carry = joined
        val stopped = drain(joined)
        if (stopped == Stopped.Suspended) parked = Parked.InCarry else dropReadCarry()
        return stopped
    }

    /**
     * The carry goes back once every byte of it was read. A joined chunk is the carry before its first frame is handled, so that
     * [release] frees it when the handler throws or is cancelled.
     */
    private fun dropReadCarry() {
        val held = carry ?: return
        if (held.remaining() > 0) return
        held.freeIfNeeded()
        carry = null
    }

    private fun drain(held: ReadBuffer): Stopped {
        while (held.remaining() > 0) {
            val declared = declared(held)
            if (declared < 0) return Stopped.Partial
            if (!belongsOnLoop(declared)) return Stopped.NeedsWorker
            if (declared > held.remaining()) return Stopped.Partial
            if (frame(held, declared)) return Stopped.Suspended
        }
        return Stopped.Done
    }

    /** The declared size of the next frame of [held], or -1 when it is not known yet; throws past the bound. */
    private fun declared(held: ReadBuffer): Int {
        val declared = look.declaredBytes(held, framing)
        if (declared < 0) return -1
        if (declared < 1 || declared > bound) throw FrameTooLargeException(declared, maxFrameBytes)
        return declared.toInt()
    }

    private fun belongsOnLoop(declared: Int): Boolean = onLoopAllowed && policy.place(decoder, declared) == DecodePlace.Loop

    /** Delivers the frame of [size] bytes at [held]'s position; answers whether a handler suspended on it (the view stays lent). */
    private fun frame(
        held: ReadBuffer,
        size: Int,
    ): Boolean {
        val began = clock.now().raw
        val value = decode(held, size)
        var suspended = false
        try {
            current = value
            val result =
                try {
                    start.startOnThisThread(this, finished)
                } finally {
                    current = null
                }
            suspended = result === COROUTINE_SUSPENDED
        } finally {
            if (!suspended) view.end()
        }
        val took = clock.now().raw - began
        if (took > heldBoundNanos) overran(took)
        return suspended
    }

    /** Lends [held]'s next [size] bytes to the view and decodes them; [held] moves past the frame. */
    private fun decode(
        held: ReadBuffer,
        size: Int,
    ): T {
        val start = held.position()
        val limit = held.limit()
        held.setLimit(start + size)
        view.lend(held)
        try {
            // A codec that decoded to the view itself gets this frame's slice: the view is lent again next frame.
            return view.valueOf(decoder.decode(view, DecodeContext.Empty))
        } catch (thrown: Throwable) {
            view.end()
            throw thrown
        } finally {
            held.setLimit(limit)
            held.position(start + size)
        }
    }

    private fun overran(tookNanos: Long) {
        // The first few of a connection are told; a callback that is slow every time is not a thousand facts.
        if (reported.fetchAndAdd(1) < MAX_REPORTS) watch(tookNanos.nanoseconds, heldBoundNanos.nanoseconds)
    }

    // ---- a handler that suspended ----

    /** Where a suspended handler's frame and the bytes after it are: the connection's chunk, kept, or the feed's carry. */
    private sealed interface Parked {
        data object Nothing : Parked

        class InChunk(
            val chunk: PlatformBuffer,
        ) : Parked

        data object InCarry : Parked
    }

    /**
     * Any thread (the one the handler finished on): the suspended handler returned or threw. The rest of what was parked runs on
     * a worker, then whatever came meanwhile, and the connection reads again.
     */
    @OptIn(DelicateCoroutinesApi::class) // ATOMIC: see below
    private fun handlerFinished(result: Result<Unit>) {
        view.end()
        result.exceptionOrNull()?.let { fail(it) }
        // Atomic: a connection that ended cancelled the scope, and what is parked must still go back. Not startOwed: [afterThePass] is ours and
        // refuses nothing, and a frame whose handler suspends would cost 16 B more.
        @Suppress("ATOMIC_START")
        scope.launch(afterThePass, start = CoroutineStart.ATOMIC) { afterParked() }
    }

    private suspend fun afterParked() {
        try {
            if (!over.load()) {
                when (val was = parked) {
                    is Parked.InChunk -> drainOnWorker(was.chunk)
                    Parked.InCarry -> carry?.let { drainOnWorker(it) }
                    Parked.Nothing -> Unit
                }
            }
        } catch (thrown: Throwable) {
            fail(thrown)
        } finally {
            unpark()
        }
        try {
            if (!over.load()) flushOnWorker()
        } finally {
            inPass.store(0)
            if (over.load()) releaseOnce()
        }
        // Frames that came meanwhile were copied for a worker: on the connection's thread they go on a worker's turn.
        if (onLoopThread() && !queued.isEmpty) withContext(workers) { work() } else work()
        if (!over.load() && paused.compareAndSet(expectedValue = true, newValue = false)) resumeReading()
    }

    /** What a suspended handler held goes back: a part of a frame left in the chunk is copied first. */
    private fun unpark() {
        when (val was = parked) {
            is Parked.InChunk -> {
                if (!over.load() && was.chunk.remaining() > 0) carry = keep(was.chunk)
                port?.giveBack(was.chunk) ?: was.chunk.freeIfNeeded()
            }
            Parked.InCarry -> dropReadCarry()
            Parked.Nothing -> Unit
        }
        parked = Parked.Nothing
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
        // The scope ends only with the feed ([onEnd], [fail]), and then who ended it frees what is queued.
        @Suppress("LAUNCH_WITHOUT_END")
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
                if (!over.load()) assembleOnWorker(next)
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
                resumeReading()
            }
        }
    }

    /** [assemble] on a worker: every frame is delivered here, whatever its size; a handler that suspends suspends the worker. */
    private suspend fun assembleOnWorker(chunk: ReadBuffer) {
        val held = carry
        if (held == null) {
            drainOnWorker(chunk)
            if (chunk.remaining() > 0) carry = keep(chunk)
            return
        }
        val joined = join(held, chunk)
        carry = joined
        drainOnWorker(joined)
        dropReadCarry()
    }

    private suspend fun drainOnWorker(held: ReadBuffer) {
        while (held.remaining() > 0) {
            val declared = declared(held)
            if (declared < 0 || declared > held.remaining()) return
            // Resumed on the connection's thread, a frame that does not belong there goes to a worker with all that follows it.
            if (onLoopThread() && !belongsOnLoop(declared)) return withContext(workers) { drainOnWorker(held) }
            val value = decode(held, declared)
            try {
                handler.onFrame(value, reply)
            } finally {
                view.end()
            }
        }
    }

    // ---- replies ----

    /** The connection's thread: what the pass queued leaves in one send, as the socket takes it. */
    private fun flushReplies() {
        val out = reply.takeOwed() ?: return
        sent(out.remaining().toLong())
        val to = port
        if (to == null || to.sendNow(out, replyDone)) reply.released()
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

    /** A reply too big to copy: [queued] and [bytes] leave together, from where they are, and this returns once the socket took them. */
    private suspend fun writeBig(
        queued: PlatformBuffer?,
        bytes: ReadBuffer,
    ) {
        sent((queued?.remaining() ?: 0).toLong() + bytes.remaining())
        val to = port
        if (to != null) return to.write(queued, bytes)
        if (queued != null) link.write(queued)
        link.write(bytes)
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
