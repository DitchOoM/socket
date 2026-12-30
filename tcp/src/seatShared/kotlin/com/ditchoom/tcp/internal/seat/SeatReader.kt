@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.HeldOver
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LocalStall
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.decode.LoopFrameAsk
import com.ditchoom.tcp.ChunkUse
import com.ditchoom.tcp.FrameFeed
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.yield
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * A seat's read side. A read takes bytes read ahead, else reads the channel inline (no loop, no hand-off) and only
 * when nothing is there waits for the loop, which reads into a pooled buffer, parks it as read ahead and wakes the
 * reader to take it. One reader at a time ([WhoReads]); the loop's side runs only on the loop.
 *
 * A chunk that did not fill its buffer emptied the channel, so the read after it finds nothing and would be a system call for that
 * answer: while the loop still watches the channel and has not seen it readable again, a read waits without looking. Nothing is lost
 * by it, because the loop's poller reports a channel for as long as it is readable ([com.ditchoom.io.loop.Reports.WhileReady]): bytes,
 * or an end, that came between are reported to the wait, or were reported before it, which turned interest off and sends the read to
 * the channel itself.
 *
 * Read interest stays on after a delivery, so the next wait (a request's reply, say) costs no hop to the loop; the
 * loop drops it only when the channel turns readable with nobody owed the bytes, and the state records that
 * ([ReadState.Idle.Unarmed]), so the next wait asks for it again.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class SeatReader(
    channel: ChannelRead,
    private val buffers: ChunkSource,
    private val loopSide: ReadInterest,
    private val wake: Wake = Wake.OffThisThread,
    private val deadlines: ReadDeadlines = ReadDeadlines.None,
    /** How the stream ended, whichever of the seat's reads and writes learns it first; it tells [ended]. */
    ends: StreamEnds = StreamEnds(),
) {
    private val state = AtomicReference<ReadState>(ReadState.Idle.Unarmed)
    private val chunks = ChannelChunks(channel, buffers, ends)
    private val slot = ReadState.Slot()
    private val aheadArmed = ReadState.Ahead(ReadState.Idle.Armed, slot)
    private val aheadUnarmed = ReadState.Ahead(ReadState.Idle.Unarmed, slot)

    /**
     * The frame the parked reader asked the loop to decode for it, set by the reader before it waits and cleared when the wait
     * ended; read on the loop only while the state shows a reader waiting, which orders it after the set.
     */
    @Volatile
    private var ask: LoopFrameAsk? = null

    /** Reader only: the next wait may have the loop decode a small whole frame ([LoopFrameAsk]); null when it may not. */
    fun placing(ask: LoopFrameAsk?) {
        this.ask = ask
    }

    /** The latest deadline that expired a wait, by the due it named; only the loop writes it. */
    @Volatile
    private var expiry: Expiry = Expiry.NotExpired

    /**
     * The read's limit and the due its wait is named by, set by [read] and read back where it waits. Fields, not parameters,
     * so a read carries no extra state across its suspension: one with no deadline allocates what it did before deadlines.
     * One reader at a time.
     */
    private var limit: Duration = Duration.INFINITE
    private var waitDue = 0L

    /** Whether a [readNow] just found the channel empty: the read after it waits at once, and does not ask the channel again. */
    private var looked = Looked.NotYet

    /** Reader only: the reads answered from the channel at once, in a row. A field, not an [InlineRun]: an idle connection pays for every object. */
    private var inline = 0

    /** Reader only: whether the next [read] lets the others on its thread run before it asks the channel. */
    fun owesTurn(): Boolean = inline >= InlineRun.LONGEST - 1

    /** Lets the others on the caller's thread run before the next read. */
    suspend fun giveTurn() {
        inline = 0
        yield()
    }

    /** [read] within [timeout]: a wait that outlasts it throws [ReadDeadlineExpired]. */
    suspend fun read(
        timeout: Duration,
        eof: () -> Throwable,
    ): PlatformBuffer {
        limit = timeout
        return readLoop(eof)
    }

    suspend fun read(eof: () -> Throwable): PlatformBuffer = read(Duration.INFINITE, eof)

    /** Reader only: the bytes already read ahead, taken with no suspension (so no frame), else what [read] gives. */
    inline fun takeAheadOr(read: () -> PlatformBuffer): PlatformBuffer {
        while (true) {
            val now = state.load() as? ReadState.Ahead ?: return read()
            val bytes = slot.buffer
            if (state.compareAndSet(now, now.then)) return bytes
        }
    }

    /**
     * Bytes, never empty. Throws [eof] at the end of the stream and the failure once the channel failed. A caller
     * already cancelled takes nothing: what was read ahead stays for the next read.
     */
    private suspend fun readLoop(eof: () -> Throwable): PlatformBuffer {
        currentCoroutineContext().ensureActive()
        if (looked == Looked.FoundNothing) {
            looked = Looked.NotYet
            awaitLoop()
        }
        while (true) {
            when (val now = state.load()) {
                is ReadState.Ahead -> {
                    val bytes = slot.buffer
                    if (state.compareAndSet(now, now.then)) return bytes
                }
                // The loop's last read emptied the channel and the loop has seen nothing since: it reads what comes, with no look here.
                ReadState.Idle.Armed -> awaitLoop()
                ReadState.Idle.Unarmed -> return readInline() ?: continue
                ReadState.Abandoned -> awaitLoop()
                ReadState.Finished -> throw eof()
                is ReadState.Failed -> throw now.cause
                // Only one reader at a time: a second one is a caller bug, refused before any byte moves.
                is ReadState.Waiting, ReadState.Pushing -> throw ConcurrentRead()
            }
        }
    }

    /**
     * Reader only: [look], but for a channel that the loop's last read emptied and that the loop has seen nothing on since
     * ([ReadState.Idle.Armed]): [NotNow] with no call, and the [read] that follows waits for the loop, which watches the channel already.
     */
    fun readNow(eof: () -> Throwable): Any = if (state.load() === ReadState.Idle.Armed) NotNow else look(eof)

    /** Reader only: the bytes there now; [NotNow] when a [read] must wait for them; or the failure, or [eof], it would throw. */
    fun look(eof: () -> Throwable): Any {
        looked = Looked.NotYet
        while (true) {
            when (val now = state.load()) {
                is ReadState.Ahead -> {
                    val bytes = slot.buffer
                    if (state.compareAndSet(now, now.then)) return bytes
                }
                is ReadState.Idle -> {
                    val got = chunks.read()
                    if (got is PlatformBuffer) return got.also { inline++ }
                    if (got is ReadState) {
                        end(got)
                    } else {
                        looked = Looked.FoundNothing
                        return NotNow
                    }
                }
                ReadState.Abandoned -> return NotNow
                ReadState.Finished -> return eof()
                is ReadState.Failed -> return now.cause
                is ReadState.Waiting, ReadState.Pushing -> return ConcurrentRead()
            }
        }
    }

    /** Bytes read now, or null once the state may have moved (the stream ended, the reader waited or gave its turn): the caller looks again. */
    private suspend fun readInline(): PlatformBuffer? {
        if (owesTurn()) {
            giveTurn()
            return null
        }
        val got = chunks.read()
        if (got is PlatformBuffer) return got.also { inline++ }
        if (got is ReadState) end(got) else awaitLoop()
        return null
    }

    /**
     * Waits until the loop moved the state on (bytes read ahead, the end, a failure); the caller then looks again. The
     * state is read and claimed in one place, because the loop may move it between the caller's look and this wait.
     * A reader gives up here, on its own thread, never in a cancellation handler: the loop's wake then allocates
     * nothing, and bytes delivered meanwhile stay read ahead.
     *
     * A finite [limit] arms the seat's one read deadline only once the reader waits, and disarms it when the wait ends.
     * The deadline passing wakes the reader with [ReadDeadlineExpired]; the loop keeps reading for the abandoned read.
     */
    internal suspend fun awaitLoop() {
        if (limit.isFinite()) waitDue = deadlines.dueIn(limit)
        try {
            suspendCancellableCoroutine<Unit> { cont -> park(cont) }
        } catch (cancelled: CancellationException) {
            // Only this caller waits ([WhoReads]), so a cancelled waiter still waiting is this one.
            val now = state.load()
            if (now is ReadState.Waiting && now.reader.isCancelled) state.compareAndSet(now, ReadState.Abandoned).let { }
            throw cancelled
        } finally {
            if (limit.isFinite()) deadlines.disarm()
        }
        // Written by the loop before it woke this reader, so the wake orders it before this look.
        val said = expiry
        if (said is Expiry.Fired && said.due == waitDue && limit.isFinite()) throw ReadDeadlineExpired(waitDue, said.stall)
    }

    private fun park(cont: CancellableContinuation<Unit>) {
        val finite = limit.isFinite()
        val waiting = if (finite) ReadState.Timed(cont, waitDue) else ReadState.Waiting(cont)
        while (true) {
            when (val now = state.load()) {
                // Only Unarmed asks for read interest; Armed and Abandoned have it on still.
                is ReadState.Idle, ReadState.Abandoned ->
                    if (state.compareAndSet(now, waiting)) {
                        if (now === ReadState.Idle.Unarmed) loopSide.armRead()
                        // Armed only once the wait is published: a deadline that fires finds it.
                        if (finite) deadlines.arm(waitDue)
                        return
                    }
                // Moved since the caller looked (bytes read ahead, the end, a failure, a second reader): look again.
                is ReadState.Ahead, ReadState.Finished, is ReadState.Failed, is ReadState.Waiting, ReadState.Pushing -> {
                    cont.resumeWith(Result.success(Unit))
                    return
                }
            }
        }
    }

    /**
     * Loop thread: the read deadline named [due] fired, with [stall] what the loop showed. A wait still waiting under that
     * name is abandoned and its reader woken to learn it; a wait the loop delivered to, or that another deadline names,
     * is left alone.
     *
     * The channel is asked once more first: a read may have begun its wait with no look of its own, and bytes that were there when it began
     * are its answer, however short its deadline.
     */
    fun expire(
        due: Long,
        stall: LocalStall,
    ) {
        val waits = state.load()
        if (waits !is ReadState.Timed || waits.due != due) return
        // Whether interest stays is the loop's next readiness to say: a state that has it off turns it off then.
        readFor()
        val now = state.load()
        if (now is ReadState.Timed && now.due == due && state.compareAndSet(now, ReadState.Abandoned)) {
            expiry = Expiry.Fired(due, stall)
            wake.wake(now.reader)
        }
    }

    /**
     * Loop thread: the channel is readable. Returns whether read interest stays on: after a delivery it does (the
     * reader will likely wait again); readiness with nobody owed the bytes turns it off, recorded in the state first,
     * so a wait published after that asks for it again and a wait published before it is read for here.
     */
    fun readable(): Boolean {
        while (true) {
            when (val now = state.load()) {
                is ReadState.Waiting, ReadState.Abandoned -> return readFor()
                // Nobody asked: the loop leaves the channel to the reader, and the reader's next wait arms again.
                ReadState.Idle.Armed -> if (state.compareAndSet(now, ReadState.Idle.Unarmed)) return false
                aheadArmed -> if (dropInterestAhead()) return false
                ReadState.Pushing -> return pushFor()
                ReadState.Idle.Unarmed, is ReadState.Ahead, ReadState.Finished, is ReadState.Failed -> return false
            }
        }
    }

    /**
     * Loop thread, having seen [aheadArmed]: records read interest off. The bytes ahead may be others than the ones seen
     * (the reader took those and left new ones unread meanwhile): the state moves and the [slot] stays, so no bytes do.
     */
    internal fun dropInterestAhead(): Boolean = state.compareAndSet(aheadArmed, aheadUnarmed)

    /** Loop thread: reads for the reader that waits or gave up. Returns whether read interest stays on. */
    private fun readFor(): Boolean {
        val buffer = chunks.read()
        if (buffer is ReadState) {
            end(buffer)
            return false
        }
        // The write call that decides the end wakes the reader ([ended]): the loop has nothing to read again.
        if (buffer === EndUndecided) return false
        if (buffer !is PlatformBuffer) return true
        // A reader that waits for a frame: a small whole one is decoded here, in the pass that read it, and the reader takes the value.
        ask?.offer(buffer)
        // A full chunk likely left more queued: the reader takes it inline, so interest goes off rather than wake the
        // loop again for bytes the reader will have taken. A short one drained the channel: interest stays for the next wait.
        val ahead = if (buffer.limit() < buffer.capacity) aheadArmed else aheadUnarmed
        return deliver(buffer, ahead) && ahead === aheadArmed
    }

    /**
     * Loop thread: parks [buffer] read ahead in [ahead] and wakes a waiting reader, which takes it itself. Returns
     * false when the seat had closed meanwhile and the bytes were dropped.
     */
    private fun deliver(
        buffer: PlatformBuffer,
        ahead: ReadState.Ahead,
    ): Boolean {
        while (true) {
            when (val now = state.load()) {
                is ReadState.Waiting, ReadState.Abandoned -> {
                    slot.buffer = buffer
                    if (state.compareAndSet(now, ahead)) {
                        if (now is ReadState.Waiting) wake.wake(now.reader)
                        return true
                    }
                }
                // Closed meanwhile: nobody will take these bytes.
                ReadState.Finished, is ReadState.Failed -> {
                    buffers.giveBack(buffer)
                    return false
                }
                // Only a reader leaves Ahead for Idle, and the loop reads only while one is owed bytes: never these.
                is ReadState.Idle, is ReadState.Ahead, ReadState.Pushing -> throw ReadOutOfTurn()
            }
        }
    }

    /**
     * Any thread: the stream ended or failed. A waiting reader is woken to learn it; bytes read ahead go back to their source. A receiver
     * that has not had yet what came before it is told of the sender's end behind that ([startPush]), and at once that the stream broke.
     */
    private fun end(end: ReadState) {
        while (true) {
            val now = state.load()
            when (now) {
                is ReadState.Failed -> return
                // A receiver may still be at work on what came before the peer's end: that the connection broke since then ends it.
                ReadState.Finished -> {
                    val receiver = pushEnds
                    if (receiver != null && end is ReadState.Failed && state.compareAndSet(now, end)) receiver.ended(end)
                    return
                }
                else -> if (!state.compareAndSet(now, end)) continue
            }
            when (now) {
                is ReadState.Waiting -> wake.wake(now.reader)
                is ReadState.Ahead -> buffers.giveBack(slot.buffer)
                ReadState.Pushing -> if (end is ReadState.Failed || pushed?.start == FrameFeed.Start.Over) pushEnds?.ended(end)
                else -> Unit
            }
            return
        }
    }

    /** The writer's thread: how the stream ended, for a read that met the end of it while a write call was in the operating system. */
    fun ended(known: StreamEnd.Known) = end(readStateOf(known))

    /** Any thread: the channel failed or closed with [cause]. */
    fun fail(cause: Throwable) = end(ReadState.Failed(cause))

    /**
     * Reader only, after a read: [buffer]'s unread rest is the next read's, before anything the channel holds. The read
     * left the state [ReadState.Idle] and the loop reads only for a waiting reader, so nobody else fills the [slot] now;
     * read interest stays as it is. A stream that failed meanwhile takes nothing more: the buffer goes back to its source.
     */
    fun unread(buffer: PlatformBuffer) {
        while (true) {
            when (val now = state.load()) {
                is ReadState.Idle -> {
                    slot.buffer = buffer
                    val ahead = if (now === ReadState.Idle.Armed) aheadArmed else aheadUnarmed
                    if (state.compareAndSet(now, ahead)) return
                }
                ReadState.Finished, is ReadState.Failed -> {
                    buffers.giveBack(buffer)
                    return
                }
                is ReadState.Waiting, ReadState.Abandoned, is ReadState.Ahead, ReadState.Pushing -> throw UnreadOutOfTurn()
            }
        }
    }

    // ---- a receiver that has the connection ----

    /** Whether what the loop reads goes to a receiver, whose code [readable] then runs. */
    val hasReceiver: Boolean get() = state.load() === ReadState.Pushing

    @Volatile
    private var pushed: FrameFeed<*>? = null

    @Volatile
    private var pushEnds: PushEnds? = null

    /** Bytes read ahead when the receiver took the connection: the loop hands them over first. */
    @Volatile
    private var pending: PlatformBuffer? = null

    /**
     * Any thread, once: [feed] has the connection from now on (what the loop reads goes to it, on the loop's thread) and
     * [ends] is told how the stream ended. What the connection's reads [held] is its first, before anything read here. Refused while a
     * reader waits; then [held] stays its owner's.
     */
    fun push(
        feed: FrameFeed<*>,
        held: HeldOver,
        ends: PushEnds,
    ): PushInstall {
        feed.beginsWith(held)
        return pushed(feed, ends).also { if (it !== PushInstall.Installed) feed.beginsWith(HeldOver.Nothing) }
    }

    private fun pushed(
        feed: FrameFeed<*>,
        ends: PushEnds,
    ): PushInstall {
        while (true) {
            when (val now = state.load()) {
                is ReadState.Idle, ReadState.Abandoned -> {
                    pushed = feed
                    pushEnds = ends
                    if (state.compareAndSet(now, ReadState.Pushing)) return PushInstall.Installed
                }
                is ReadState.Ahead -> {
                    pushed = feed
                    pushEnds = ends
                    pending = slot.buffer
                    if (state.compareAndSet(now, ReadState.Pushing)) return PushInstall.Installed
                    pending = null
                }
                ReadState.Finished, is ReadState.Failed -> return PushInstall.Over(now)
                is ReadState.Waiting, ReadState.Pushing -> return PushInstall.Busy
            }
        }
    }

    /**
     * Loop thread, once after [push]: the receiver begins with what the connection's reads held, and then with what was read ahead, which it
     * takes also when a handler of the first waits. The sender's end that another thread learnt meanwhile is told after them ([end]).
     * Answers whether to read on.
     */
    fun startPush(): Boolean {
        val feed = pushed ?: return true
        if (feed.start == FrameFeed.Start.Over) return true
        var readOn = feed.begin() == ChunkUse.Read
        val ahead = pending
        if (ahead != null) {
            pending = null
            if (!handOver(feed, ahead)) readOn = false
        }
        feed.startIsOver()
        // After it said so: [end] looks the other way round, so one of the two tells it, or both, which the feed takes as one.
        if (state.load() === ReadState.Finished) pushEnds?.ended(ReadState.Finished)
        return readOn
    }

    /** Loop thread: [buffer] to the receiver; it goes back to the pool unless the receiver keeps it. Answers whether to read on. */
    private fun handOver(
        feed: FrameFeed<*>,
        buffer: PlatformBuffer,
    ): Boolean {
        var use = ChunkUse.Pause
        try {
            use = feed.onChunk(buffer)
        } finally {
            if (use != ChunkUse.Kept) buffers.giveBack(buffer)
        }
        return use == ChunkUse.Read
    }

    /** A chunk the receiver kept and has given back ([KeptChunks][com.ditchoom.tcp.KeptChunks]): at most one, as one handler at a time keeps one. */
    private val keptBack = AtomicReference<PlatformBuffer?>(null)

    /** Any thread: the receiver is done with [chunk]; [returnKept] gives it back on the loop's thread. */
    fun keptReturned(chunk: PlatformBuffer) {
        check(keptBack.compareAndSet(null, chunk)) { "a receiver kept two chunks at once" }
    }

    /** Loop thread: the chunk the receiver gave back goes to the pool. */
    fun returnKept() {
        buffers.giveBack(keptBack.exchange(null) ?: return)
    }

    /** Loop thread: the channel is readable and a receiver has it. Returns whether read interest stays on. */
    private fun pushFor(): Boolean {
        val feed = pushed ?: return false
        // What was read ahead when the receiver took the connection is the stream's first bytes, whichever wake comes first.
        if (!startPush()) return false
        repeat(PUSH_READS_A_TURN) {
            val buffer = chunks.read()
            if (buffer is ReadState) {
                end(buffer)
                return false
            }
            if (buffer === EndUndecided) return false
            if (buffer !is PlatformBuffer) return true
            if (!handOver(feed, buffer)) return false
        }
        // A full turn of reads: the channel may hold more, and the selector says so again.
        return true
    }

    private companion object {
        /** The most chunks a receiver is given in one turn of the loop, so a peer that sends without end cannot hold it. */
        const val PUSH_READS_A_TURN = 16
    }
}

/** Told when a stream a receiver has ended. */
internal fun interface PushEnds {
    fun ended(state: ReadState)
}

/** What [SeatReader.push] came to. */
internal sealed interface PushInstall {
    data object Installed : PushInstall

    data object Busy : PushInstall

    class Over(
        val state: ReadState,
    ) : PushInstall
}
