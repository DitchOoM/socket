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
import com.ditchoom.io.Begins
import com.ditchoom.io.ByteIn
import com.ditchoom.io.HeldOver
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.decode.DecodePlace
import com.ditchoom.io.decode.DecodePolicy
import com.ditchoom.io.decode.FrameLook
import com.ditchoom.io.ownWork
import com.ditchoom.io.read
import com.ditchoom.io.startOwed
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.SendFailed
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.asEnd
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SlowStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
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
 * What the feed holds of frames (the carry, the queued chunks) goes back once, when it has ended and nobody uses it any more: [users]
 * counts who does. The replies are not part of that: a handler may reply from any thread, and [ReplyTurns] alone says whose turn it is.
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
    private val link: TcpConnection,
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
    private val scope: CoroutineScope = CoroutineScope(ownWork),
) {
    private val bound = maxFrameBytes.toIntClamped()
    private val look = FrameLook()
    private val view = LoopView()

    /** The replies, sent the way the thread that asks may send them. Who may touch them is theirs to say ([ReplyTurns]). */
    private val reply =
        ReplyQueue(
            memory,
            replyCap.toIntClamped(),
            route =
                object : ReplyRoute {
                    override fun inPass(): Boolean = pass.load() !== Pass.Between && onLoopThread()

                    override fun sendQueued() = if (inPass()) flushReplies() else flushBeside()

                    override suspend fun writeLarge(
                        queued: PlatformBuffer?,
                        bytes: ReadBuffer,
                    ) = writeBig(queued, bytes)
                },
        )

    /** What the connection's reads held when this took their place, until [begin] has handled it: owned as [carry] is. */
    @Volatile
    private var heldOver: HeldOver = HeldOver.Nothing

    /** Before the feed has the connection: [held] is the stream's next bytes, before the first chunk ([begin]). */
    internal fun beginsWith(held: HeldOver) {
        heldOver = held
    }

    /** Whether the feed has had all that was there before it: written by the connection's thread, once ([startIsOver]). */
    internal enum class Start { Owed, Over }

    @Volatile
    internal var start: Start = Start.Owed
        private set

    /** The connection's thread: the feed was given what the reads held and what was read ahead. What comes now comes from the socket. */
    internal fun startIsOver() {
        start = Start.Over
    }

    /** What the frame logic holds of a frame that has not all arrived: owned by whoever runs the feed. */
    private var carry: PlatformBuffer? = null

    private var port: FeedPort? = null

    /** Told what came of a pass's replies the socket did not take at once: one object, so a send allocates none. */
    private val repliesOut =
        object : RepliesOut {
            override fun sent() = reply.turns.released()

            override fun notSent(why: Failure) {
                // Before who waits for the queue goes on: the first end told is the one that counts.
                writeFailed(why)
                reply.turns.released()
            }
        }

    /** The connection's side (see [FeedPort]): set once, before the first chunk. Without one, everything runs on workers. */
    fun attach(port: FeedPort) {
        this.port = port
    }

    private fun resumeReading() = port?.resumeReading()

    private fun onLoopThread(): Boolean = port?.onLoopThread() == true

    /**
     * Who runs the frames. [LOOP]: the connection's thread. Otherwise a worker does: [OWNED], with [RUNS] while one runs or is about to,
     * [COMING] while the connection's thread copies a chunk for it, and [NEWS] once that chunk is in [queued] and the worker has not looked
     * since. [LAST]: the sender has finished, and the worker that finds nothing more ends the feed. One word, so a worker that finds
     * nothing to do leaves in one step and touches nothing of the feed after it.
     */
    private val stage = AtomicInt(LOOP)

    /** The feed's end, and how many use what it holds of frames: the pass, a worker's turn, a suspended handler. */
    private val users = FeedUsers { release() }

    @Suppress("UNDELIVERED_ELEMENT") // Nobody waits in a receive, and [release] frees what is left.
    private val queued = Channel<PlatformBuffer>(Channel.UNLIMITED)
    private val queuedBytes = AtomicLong(0L)
    private val paused = AtomicBoolean(false)
    private val reported = AtomicInt(0)

    /** The bytes the reply buffer holds room for now (0 while it has none): it follows what the replies need, within the cap. */
    val replyBufferBytes: Int get() = reply.turns.bufferBytes

    /** Whether the decoder may run on the connection's thread at all: only a view codec's value is safe to lend. */
    private val onLoopAllowed = decoder is ViewCodec<*>

    // ---- a handler that may suspend ----

    /** The frame a handler is being started with: set and cleared around the start, on the connection's thread. */
    private var current: Any? = null

    /** Where a suspended handler's bytes are until it returns. */
    private var parked: Parked = Parked.Nothing

    private val afterThePass = ResumeWhereItCompletes()

    /** The feed's one completion for every handler started on the connection's thread: resumed only by one that suspended. */
    private val finished =
        object : Continuation<Unit> {
            override val context: CoroutineContext = scope.coroutineContext + afterThePass

            override fun resumeWith(result: Result<Unit>) = handlerFinished(result)
        }

    /** Where the connection's thread is, and what waits until its pass is over. */
    private val pass = AtomicReference<Pass>(Pass.Between)

    private sealed interface Pass {
        data object Between : Pass

        /** The connection's thread is inside [onChunk]. */
        sealed interface Running : Pass

        data object Alone : Running

        /** A resumption of a handler, or of a child of its, came meanwhile, after what [before] holds: [goesOn] once the pass is over. */
        class Holds(
            var before: Pass,
            val goesOn: Runnable,
        ) : Running
    }

    /** Where work that does not belong on the connection's thread runs: the scope's own dispatcher. */
    private val workers: CoroutineDispatcher =
        scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher ?: ownWork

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
            while (true) {
                when (val now = pass.load()) {
                    Pass.Between -> return route(here, context, block)
                    is Pass.Running -> if (pass.compareAndSet(now, Pass.Holds(now, Runnable { route(here, context, block) }))) return
                }
            }
        }

        private fun route(
            fromLoop: Boolean,
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (fromLoop) loopTurns().add(block) else workers.dispatch(context, block)
        }

        /** What waited for the pass goes on, in the order it came: a handler may have started any number of children in the pass. */
        fun goOn(held: Pass) {
            var latestFirst = held
            var inOrder: Pass = Pass.Between
            while (latestFirst is Pass.Holds) {
                val earlier = latestFirst.before
                latestFirst.before = inOrder
                inOrder = latestFirst
                latestFirst = earlier
            }
            while (inOrder is Pass.Holds) {
                inOrder.goesOn.run()
                inOrder = inOrder.before
            }
        }
    }

    /** Made with the first resumption: a connection whose handlers never suspend holds none. On the connection's thread only. */
    private var turns: Turns = Turns.NoneYet

    private fun loopTurns(): LoopTurns =
        when (val now = turns) {
            is LoopTurns -> now
            Turns.NoneYet ->
                LoopTurns(
                    clock,
                    policy,
                    object : TurnRunner {
                        override fun ask(turns: Runnable) {
                            port?.runOnLoop(turns)
                        }

                        override fun resume(block: Runnable) = contained(block)
                    },
                ).also { turns = it }
        }

    /**
     * [block], run on the connection's thread: the time it holds the thread is measured against the same bound as a frame's, and what it throws
     * ends this connection, not the thread, which serves others too.
     */
    private fun contained(block: Runnable) {
        val began = clock.now().raw
        try {
            block.run()
            val took = clock.now().raw - began
            if (took > heldBoundNanos) overran(took)
        } catch (thrown: Throwable) {
            fail(thrown)
        }
    }

    /** The start of the handler for [current]: a reference to a function that tail-calls the handler, made once. */
    private val handling: suspend FrameFeed<T>.() -> Unit = FrameFeed<T>::handleCurrent

    @Suppress("UNCHECKED_CAST")
    private suspend fun handleCurrent() = handler.onFrame(current as T, reply)

    /**
     * The connection's thread, before every [onChunk]: what the connection's reads held goes first, read where it lies. They counted it as
     * received. Answers as [onChunk]; what a suspended handler still reads is kept and given back here, so never [ChunkUse.Kept].
     */
    internal fun begin(): ChunkUse {
        if (heldOver === HeldOver.Nothing) return ChunkUse.Read
        // While this uses the feed nobody else gives back what it holds ([release]).
        if (!users.enter()) return ChunkUse.Pause
        try {
            val held =
                when (val now = heldOver) {
                    is HeldOver.Bytes -> now
                    HeldOver.Nothing -> return ChunkUse.Read
                }
            heldOver = HeldOver.Nothing
            var use = ChunkUse.Pause
            try {
                use = runPass(held.bytes, {}) { Parked.InHeldOver(held) }
            } finally {
                if (use != ChunkUse.Kept) held.giveBack()
            }
            return if (use == ChunkUse.Read) use else ChunkUse.Pause
        } finally {
            users.left()
        }
    }

    /**
     * The connection's thread: [chunk] has arrived. What the feed keeps of it is copied, unless a handler suspended while reading
     * it ([ChunkUse.Kept]); otherwise [chunk] is the connection's again when this returns.
     */
    fun onChunk(chunk: PlatformBuffer): ChunkUse = runPass(chunk, received) { Parked.InChunk(chunk) }

    /** A pass over [chunk], which [counts] is told of. [parksIn] is where the bytes are when a handler suspends while it reads them there. */
    private inline fun runPass(
        chunk: ReadBuffer,
        counts: (ReadBuffer) -> Unit,
        parksIn: () -> Parked,
    ): ChunkUse {
        if (!users.enter()) return ChunkUse.Pause
        pass.store(Pass.Alone)
        var holding = false
        try {
            counts(chunk)
            val stopped =
                try {
                    if (stage.load() != LOOP && enqueue(chunk)) Stopped.Queued else assemble(chunk, parksIn)
                } catch (thrown: Throwable) {
                    fail(thrown)
                    Stopped.Done
                }
            when (stopped) {
                Stopped.NeedsWorker -> {
                    // Before the worker has the feed: from then on the replies are the worker's too.
                    flushReplies()
                    handOver()
                }
                Stopped.Suspended -> {
                    // From here the worker has the stage: a chunk that still comes is queued for it, behind the parked bytes.
                    stage.store(OWNED or RUNS)
                    paused.store(true)
                    holding = true
                    // The pass's earlier replies leave now; the handler's own go when it is done.
                    flushReplies()
                    return if (parked !== Parked.InCarry) ChunkUse.Kept else ChunkUse.Pause
                }
                Stopped.Done, Stopped.Partial -> flushReplies()
                Stopped.Queued -> Unit
            }
            return if (!users.isOver && keepReading()) ChunkUse.Read else ChunkUse.Pause
        } catch (thrown: Throwable) {
            // It ends this connection, not the thread, which serves others too. A handler that waits still reads the chunk it has.
            fail(thrown)
            return if (holding && parked !== Parked.InCarry) ChunkUse.Kept else ChunkUse.Pause
        } finally {
            // A suspended handler's pass is not over: what the feed holds stays until it returned ([afterParked]).
            if (!holding) users.left()
            afterThePass.goOn(pass.exchange(Pass.Between))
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
     * The connection's reads ended, as [end] says. When the sender finished in order, every frame that arrived whole is still handled and the
     * replies go out first, on a worker when there is anything to wait for. Any other end is at once, also while that goes on: a suspended
     * handler is cancelled and what the feed holds goes back. The handler is told once, by the first end that ends the feed.
     */
    fun onEnd(end: End) {
        if (end != End.PeerFinished || !endsLater()) over(end)
    }

    /**
     * The connection was cut, which reads as [end], because a write of it was given up with a part out. If that write is a reply, it still has
     * its turn and says itself why it was given up; [end] is told when it does not, and for a write of anybody else.
     */
    internal fun onCut(end: End) {
        if (!reply.turns.isTaken) return over(end).let { }
        // The scope ends only with the feed, which is all this is for.
        @Suppress("LAUNCH_WITHOUT_END")
        scope.launch {
            reply.turns.awaitTurn()
            over(end)
        }
    }

    /** Whether something is left to do before the sender's end is told: then a worker does it, and ends the feed ([finish]). */
    private fun endsLater(): Boolean {
        while (true) {
            val seen = stage.load()
            if (seen == LOOP && reply.turns.isIdle) return false
            if (!stage.compareAndSet(seen, seen or OWNED or RUNS or NEWS or LAST)) continue
            if (seen and RUNS == 0) startWorker()
            return true
        }
    }

    /** The last worker, with every whole frame handled: the replies go out, then the end is told. */
    private suspend fun finish() {
        while (!reply.turns.isIdle) {
            flushOnWorker()
            reply.turns.awaitTurn()
        }
        over(End.PeerFinished)
    }

    /** Ends the feed; false when it had ended. */
    private fun over(end: End): Boolean {
        if (!users.end()) return false
        scope.cancel()
        // A handler that threw is told how its connection ends, before the end the connection's own reset brings.
        tell(end)
        users.left()
        return true
    }

    private fun fail(thrown: Throwable) {
        if (over(End.Threw(thrown))) failed(thrown)
    }

    /** A reply the link did not take: nobody may wait for its answer in vain, so the feed ends with [why] and the connection is cut. */
    private fun writeFailed(why: Failure) {
        if (over(why.asEnd())) link.abort()
    }

    /** The handler's [TcpFrameHandler.onEnd]: only by who ended the feed, so once. */
    private fun tell(end: End) {
        try {
            handler.onEnd(end)
        } catch (_: Throwable) {
            // The link already ended: nothing more is told of what its end callback threw.
        }
    }

    private fun backlogLimit(): Long = maxFrameBytes.inWholeBytes * 2

    /** Runs the feed on a worker for good, over a connection that has no loop of its own to run it on. */
    fun runOnWorkers(source: ByteIn): TcpReceiving {
        stage.store(OWNED or RUNS)
        scope.launch {
            // What the link throws ends this connection and is told, as what the handler throws is: nobody waits for this coroutine.
            val end =
                try {
                    readToTheEnd(source)
                } catch (ended: CancellationException) {
                    throw ended
                } catch (thrown: Throwable) {
                    return@launch fail(thrown)
                }
            // As on a connection's own thread: the replies go out before the sender's end is told, any other end is at once.
            if (end == End.PeerFinished) finish() else over(end)
        }
        return TcpReceiving.Receiving
    }

    /** Handles every frame of [source] until its reads end, or the feed does; how they ended. */
    private suspend fun readToTheEnd(source: ByteIn): End {
        while (!users.isOver) {
            // The link keeps what a partial frame leaves unread, so a worker needs no carry of its own.
            source
                .read(com.ditchoom.io.Deadline.UntilClosed) {
                    try {
                        drainOnWorker(unguarded())
                    } catch (thrown: Throwable) {
                        fail(thrown)
                    }
                }.fold({ }, { why -> return why.asEnd() })
            flushOnWorker()
        }
        return End.PeerFinished
    }

    // ---- the pass, on the connection's thread ----

    private enum class Stopped { Done, Partial, NeedsWorker, Suspended, Queued }

    /**
     * Decodes and delivers every whole frame of what is held (the carry, then [chunk]); what is left of a frame is kept in
     * the carry. Stops at the first frame that does not belong on the connection's thread, or at a handler that suspended.
     */
    private inline fun assemble(
        chunk: ReadBuffer,
        parksIn: () -> Parked,
    ): Stopped {
        val held = carry
        if (held == null) {
            val stopped = drain(chunk)
            if (stopped == Stopped.Suspended) {
                // The handler reads the chunk itself: kept as it is, the frames after it are read from it later.
                parked = parksIn()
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
                    handling.startOnThisThread(this, finished)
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

        /** What the connection's reads held, kept as they are. */
        class InHeldOver(
            val held: HeldOver.Bytes,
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
            try {
                if (!users.isOver) {
                    when (val was = parked) {
                        is Parked.InChunk -> drainOnWorker(was.chunk)
                        is Parked.InHeldOver -> drainOnWorker(was.held.bytes)
                        Parked.InCarry -> carry?.let { drainOnWorker(it) }
                        Parked.Nothing -> Unit
                    }
                }
            } finally {
                unpark()
            }
        } catch (thrown: Throwable) {
            fail(thrown)
        }
        try {
            if (!users.isOver) flushOnWorker()
        } finally {
            users.left()
        }
        // Frames that came meanwhile were copied for a worker: on the connection's thread they go on a worker's turn.
        if (onLoopThread() && !queued.isEmpty) withContext(workers) { work() } else work()
        if (!users.isOver && paused.compareAndSet(expectedValue = true, newValue = false)) resumeReading()
    }

    /** What a suspended handler held goes back: a part of a frame left in the chunk is copied first. */
    private fun unpark() {
        when (val was = parked) {
            is Parked.InChunk ->
                try {
                    keepRest(was.chunk)
                } finally {
                    port?.giveBack(was.chunk) ?: was.chunk.freeIfNeeded()
                }
            is Parked.InHeldOver ->
                try {
                    keepRest(was.held.bytes)
                } finally {
                    was.held.giveBack()
                }
            Parked.InCarry -> dropReadCarry()
            Parked.Nothing -> Unit
        }
        parked = Parked.Nothing
    }

    /** The part of a frame left in [chunk], which goes back, is the carry. */
    private fun keepRest(chunk: ReadBuffer) {
        if (!users.isOver && chunk.remaining() > 0) carry = keep(chunk)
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
                memory.allocate(maxOf(roomFor(held, need), MIN_CARRY).bytes)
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

    /**
     * How big the next carry is, for the [need] bytes there are now of the frame [held] begins: twice what is held, so that a frame in many
     * pieces is not copied anew for each, and all of the frame once that is within twice as much again. Never more than four times what came,
     * whatever length the frame declares; a frame is copied at most once more in all for it.
     */
    private fun roomFor(
        held: PlatformBuffer,
        need: Int,
    ): Int {
        val next = maxOf(2L * held.remaining(), need.toLong())
        val declared = look.declaredBytes(held, framing)
        return when {
            declared < 0 -> minOf(next, maxOf(need, bound).toLong())
            declared <= 2 * next -> maxOf(declared, need.toLong())
            else -> next
        }.toInt()
    }

    // ---- the worker ----

    /** Copies [chunk] for the worker; false when the worker caught up and the stage went back to the connection's thread. */
    private fun enqueue(chunk: ReadBuffer): Boolean {
        while (true) {
            val seen = stage.load()
            if (seen == LOOP) return false
            if (stage.compareAndSet(seen, seen or COMING)) break
        }
        val own = memory.allocate(chunk.remaining().bytes)
        own.write(chunk)
        own.resetForRead()
        queuedBytes.addAndFetch(own.remaining().toLong()).let { }
        queued.trySend(own)
        while (true) {
            val seen = stage.load()
            if (!stage.compareAndSet(seen, (seen and COMING.inv()) or RUNS or NEWS)) continue
            if (seen and RUNS == 0) startWorker()
            return true
        }
    }

    /** The connection's thread, which has the stage, met a frame it must not run: the rest goes to the worker, with the stage. */
    private fun handOver() {
        val rest = carry
        carry = null
        if (rest != null) {
            queuedBytes.addAndFetch(rest.remaining().toLong()).let { }
            queued.trySend(rest)
        }
        stage.store(OWNED or RUNS or NEWS)
        startWorker()
    }

    private fun startWorker() {
        // The scope ends only with the feed ([onEnd], [fail]), and then who uses the feed last frees what is queued.
        @Suppress("LAUNCH_WITHOUT_END")
        scope.launch { work() }
    }

    /** What a worker that found nothing queued does. */
    private enum class Leaving { LookAgain, Left, Finish }

    /**
     * The worker found nothing queued: it leaves, and in that step. It gives the stage back to the connection's thread, unless it
     * holds a part of a frame or the thread is just copying a chunk for a worker, which that thread then starts. After the sender's end
     * nothing more comes, and the worker keeps the stage to [finish].
     */
    private fun leaves(): Leaving {
        while (true) {
            val seen = stage.load()
            if (seen and NEWS != 0) {
                stage.compareAndSet(seen, seen and NEWS.inv()).let { }
                return Leaving.LookAgain
            }
            if (seen and LAST != 0) return Leaving.Finish
            val next = if (seen == OWNED or RUNS && carry == null) LOOP else seen and RUNS.inv()
            if (stage.compareAndSet(seen, next)) return Leaving.Left
        }
    }

    private suspend fun work() {
        while (true) {
            val next = queued.tryReceive().getOrNull()
            if (next == null) {
                when (leaves()) {
                    Leaving.LookAgain -> continue
                    Leaving.Left -> return
                    Leaving.Finish -> return finish()
                }
            }
            queuedBytes.addAndFetch(-next.remaining().toLong()).let { }
            if (!users.enter()) {
                next.freeIfNeeded()
                continue
            }
            try {
                try {
                    assembleOnWorker(next)
                } catch (thrown: Throwable) {
                    fail(thrown)
                } finally {
                    next.freeIfNeeded()
                }
                if (!users.isOver) flushOnWorker()
            } finally {
                users.left()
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

    /** The connection's thread, in its pass: what the pass queued leaves in one send, as the socket takes it. */
    private fun flushReplies() {
        if (!reply.turns.takeOwed()) return
        val out = reply.turns.owed()
        sent(out.remaining().toLong())
        val to = port ?: return reply.turns.released()
        if (to.sendNow(out, repliesOut)) repliesOut.sent()
    }

    /** A worker, between two handlers. */
    private suspend fun flushOnWorker() {
        if (!reply.turns.takeOwedAfterTurn()) return
        try {
            writeQueued(reply.turns.owed())
        } finally {
            reply.turns.released()
        }
    }

    /** What is queued leaves by itself, for a handler that waits for room: one that gives up waiting takes none of it back. */
    private fun flushBeside() {
        if (!reply.turns.takeOwed()) return
        scope.startOwed(begins = Begins.WhileActive, work = { writeQueued(reply.turns.owed()) }) { reply.turns.released() }
    }

    private suspend fun writeQueued(out: PlatformBuffer) {
        val size = out.remaining().toLong()
        link.write(out).fold({ sent(size) }, ::writeFailed)
    }

    /**
     * A reply too big to copy: [queued] and [bytes] leave together, from where they are, and this returns once the socket took them. The
     * replies [queued] are other calls', so a caller that gives up on its own waits until they are out.
     */
    private suspend fun writeBig(
        queued: PlatformBuffer?,
        bytes: ReadBuffer,
    ) {
        val size = (queued?.remaining() ?: 0).toLong() + bytes.remaining()
        val came = if (queued == null) writeBoth(null, bytes) else withContext(NonCancellable) { writeBoth(queued, bytes) }
        came.fold({ sent(size) }, {
            writeFailed(it)
            // The connection is over, and with it the handler that asked.
            currentCoroutineContext().ensureActive()
        })
    }

    private suspend fun writeBoth(
        queued: PlatformBuffer?,
        bytes: ReadBuffer,
    ): Outcome<Unit, SendFailed> {
        val to = port
        if (to != null) return to.write(queued, bytes)
        if (queued != null) link.write(queued).orReturn { return Outcome.failed(it) }
        return link.write(bytes)
    }

    /** Once, by the last user of an ended feed. */
    private fun release() {
        when (val held = heldOver) {
            is HeldOver.Bytes -> held.giveBack()
            HeldOver.Nothing -> Unit
        }
        heldOver = HeldOver.Nothing
        carry?.freeIfNeeded()
        carry = null
        while (true) queued.tryReceive().getOrNull()?.freeIfNeeded() ?: break
        reply.turns.end()
    }

    private companion object {
        const val LOOP = 0
        const val OWNED = 1
        const val RUNS = 2
        const val COMING = 4
        const val NEWS = 8
        const val LAST = 16
        const val MIN_CARRY = 4_096
        const val MAX_REPORTS = 32
    }
}

/**
 * Whether a [FrameFeed] ended, and how many use what it holds. One word: whoever ends it counts as a user until it has told so, nobody new
 * comes after the end, and [lastLeft] runs once, by the last user of an ended feed.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class FeedUsers(
    private val lastLeft: () -> Unit,
) {
    private val word = AtomicInt(0)

    val isOver: Boolean get() = word.load() and OVER != 0

    /** One more user, who calls [left] when it is done; false once the feed ended. */
    fun enter(): Boolean {
        while (true) {
            val now = word.load()
            if (now and OVER != 0) return false
            if (word.compareAndSet(now, now + 1)) return true
        }
    }

    /** Ends the feed, with the caller as a user of it; false when it had ended. */
    fun end(): Boolean {
        while (true) {
            val now = word.load()
            if (now and OVER != 0) return false
            if (word.compareAndSet(now, (now or OVER) + 1)) return true
        }
    }

    fun left() {
        if (word.addAndFetch(-1) == OVER) lastLeft()
    }

    private companion object {
        const val OVER = 1 shl 30
    }
}
