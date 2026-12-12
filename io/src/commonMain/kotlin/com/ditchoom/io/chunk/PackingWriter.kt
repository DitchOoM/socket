package com.ditchoom.io.chunk

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What a [PackingWriter] writes through: one gather write of several writes' bytes, in order, with one completion.
 * Platforms: a gathering `AsynchronousSocketChannel.write`, one `nw_connection_send` of the bytes concatenated,
 * `cork`/`uncork` around `socket.write` on Node, `writev` through io_uring.
 */
@InternalIoApi
interface GatherSink {
    /**
     * Writes the unsent bytes of the [count] writes from [first] (following [PendingWrite.nextInBatch]) as one gather,
     * in order: each write's [PendingWrite.unsentFrom] and [PendingWrite.unsent]. Then calls
     * [PackingWriter.gatherDone] with the bytes written (fewer than asked is allowed) or [PackingWriter.gatherFailed],
     * exactly once, from any thread. Whether a buffer's position moves is the platform's: the writer never reads it.
     */
    fun gather(
        first: PendingWrite,
        count: Int,
    )

    /** A caller whose bytes are in the gather now in flight stopped waiting. */
    fun takenCancelled()

    /**
     * What a caller whose bytes are in flight does once it stopped waiting and [takenCancelled] ran: a gather that read
     * the caller's memory must be over first, or the caller may free what the kernel is still reading.
     */
    val cancelledCaller: CancelledCaller get() = CancelledCaller.Leaves

    /** When a suspending caller that found the link free writes its gather. Read by that caller, the queue's new owner. */
    val start: GatherStart get() = GatherStart.Now

    /**
     * Whether this sink ever answers [start] with [GatherStart.AfterCallersTurn]: fixed for the sink's life, so a sink
     * that never does runs the immediate path with none of the deferral's bookkeeping.
     */
    val mayDefer: GatherStart get() = GatherStart.Now
}

/** When a cancelled caller whose bytes are in a gather in flight returns to its own caller. */
@InternalIoApi
enum class CancelledCaller {
    /** At once: the gather holds copies, or nothing of the caller's. */
    Leaves,

    /** Once the gather is over, uncancellably: it reads the caller's memory in place, and [GatherSink.takenCancelled] ends it. */
    WaitsForTheGather,
}

/** When the queue's new owner, a suspending caller, writes the gather it starts. */
@InternalIoApi
enum class GatherStart {
    /** At once, on its thread. */
    Now,

    /**
     * After one turn of its dispatcher, still owning the queue: the writers that run in that turn queue behind it and
     * leave in the same gather. For a contended link, where writing at once would send each write alone.
     */
    AfterCallersTurn,
}

/** What became of a write offered to the queue. */
@InternalIoApi
enum class Entry {
    /** Its gather was started. */
    Started,

    /** A gather is in flight; it goes in a later one. */
    Queued,

    /** It owns the queue, staged, and its caller starts the gather after its turn ([GatherStart.AfterCallersTurn]). */
    Deferred,

    /** The link is closed; it failed. */
    Refused,
}

/**
 * Opportunistic packing: a write goes out at once when the link is free; while a gather is in flight, writes queue,
 * and when it completes everything queued goes in ONE gather. Better than Nagle: nothing waits for an ack or a
 * timer, and a lone write is never delayed. Order is the order the writes queued.
 *
 * Lock-free: a write is one compare-and-set on [queue]; the gather's completion drains it. The completion that finds
 * nothing queued sets the queue idle in the same compare-and-set that saw it empty, so a write queued at that moment
 * is either taken or starts the next gather itself; no write waits for a wake-up that never comes.
 *
 * Allocation-free for a [PendingWrite] its owner reuses (the transport pump's); [write] allocates one per call.
 *
 * A write still queued when its caller is cancelled is skipped and its bytes are never touched. A write whose bytes
 * are in the gather in flight cannot be taken back: the sink decides (closes the link where the gather reads the
 * caller's memory, as a cancelled write always did; nothing where the bytes were copied at the start).
 */
@OptIn(ExperimentalAtomicApi::class)
@InternalIoApi
class PackingWriter(
    private val sink: GatherSink,
    /** What this writer's writes and the sink's operating-system calls are counted into: nothing, unless a test or [WriteCounting] asks. */
    val tally: WriteTally = WriteTally.Off,
    /** Resumes a suspended caller from the completing thread (on JVM, never running the caller's code there). */
    private val resume: WriterResume,
) {
    private val queue = PackingQueue()

    // Owned by whoever holds the queue busy: the starter, then each completion in turn.
    private var batchHead: PendingWrite? = null
    private var batchCount = 0

    /** Taken from the queue, in order, not yet in a gather. */
    private var rest: PendingWrite? = null

    /**
     * Writes all of [buffer]'s remaining bytes, packed with whatever else is owed. Answers how many. Whether [buffer]'s
     * position moved is the sink's: a channel that moves it (NIO) has; otherwise the caller moves it on success.
     */
    suspend fun write(buffer: ReadBuffer): Int {
        val total = buffer.remaining()
        if (total == 0) return 0
        // The immediate path stays in this function: a second suspend function would cost a continuation per write.
        if (sink.mayDefer != GatherStart.Now) return writeDeferrable(buffer, total)
        val write = SuspendedWrite(buffer, resume)
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                write.cont = cont
                submit(write)
            }
        } catch (cancelled: CancellationException) {
            cancelledAndOver(write)
            throw cancelled
        }
        return total
    }

    /**
     * Writes all of every buffer's remaining bytes, in order, as ONE gather where the link can make one: the buffers join
     * the queue together, so nothing queued by another writer lands between them, and the sink writes them in one
     * operating-system operation (a short write resumes from the exact byte, across buffer boundaries). Answers how many
     * bytes. A list longer than [MAX_BATCH] non-empty buffers (the vector limit) goes as several gathers, in order, and
     * counts a [WriteTally.split]. Position moves as in [write]: the sink's to say.
     */
    suspend fun writeGroup(buffers: List<ReadBuffer>): Int {
        var total = 0
        var runs = 0
        for (buffer in buffers) {
            val remaining = buffer.remaining()
            if (remaining > 0) {
                total += remaining
                runs++
            }
        }
        if (runs == 0) return 0
        if (runs == 1) return write(buffers.first { it.remaining() > 0 })
        if (runs > MAX_BATCH) tally.split()
        var at = 0
        var left = runs
        while (left > 0) {
            val n = minOf(left, MAX_BATCH)
            at = writeRun(buffers, at, n)
            left -= n
        }
        return total
    }

    /** The next [n] non-empty buffers from [from], as one group; answers where the next run starts. */
    private suspend fun writeRun(
        buffers: List<ReadBuffer>,
        from: Int,
        n: Int,
    ): Int {
        val group = GroupWait(resume)
        val members = arrayOfNulls<GroupMember>(n)
        var at = from
        var made = 0
        while (made < n) {
            val buffer = buffers[at++]
            if (buffer.remaining() == 0) continue
            val member = GroupMember(buffer, group)
            member.continuesGroup = made > 0
            if (made > 0) {
                members[made - 1]!!.nextInBatch = member
                member.below = members[made - 1]!!
            }
            members[made++] = member
        }
        group.last = members[n - 1]!!
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                group.cont = cont
                submitGroup(members[0]!!, group.last, n)
            }
        } catch (cancelled: CancellationException) {
            for (member in members) cancelledAndOver(member!!)
            throw cancelled
        }
        return at
    }

    /** Offers a group whose members are linked, oldest first, by [PendingWrite.nextInBatch] and (newest to oldest) [PendingWrite.below]. */
    private fun submitGroup(
        first: PendingWrite,
        last: PendingWrite,
        count: Int,
    ) {
        tally.writeCall(count)
        when (val offered = queue.offerChain(first, last)) {
            Offered.Start -> {
                var member: PendingWrite? = first
                while (member != null) {
                    member.take()
                    member = member.nextInBatch
                }
                batchHead = first
                batchCount = count
                sink.gather(first, count)
            }
            Offered.Queued -> Unit
            is Offered.Refused -> {
                var member: PendingWrite? = first
                while (member != null) {
                    val next = member.nextInBatch
                    if (member.completeAny()) member.failed(offered.cause)
                    member = next
                }
            }
        }
    }

    private val nowWrite = NowWrite(this, resume)

    /**
     * Writes all of [buffer] if the link is free, with no suspension: [Unit] once written, the [Throwable] it failed with,
     * or the [NowWrite] to wait on for what the socket did not take at once. [NotNow], with nothing taken, when the link
     * is not free or would have the caller wait a turn: then [write] it.
     */
    fun writeNow(buffer: ReadBuffer): Any {
        if (!nowWrite.claim()) return NotNow
        nowWrite.begin(buffer)
        if (!queue.start()) {
            nowWrite.free()
            return NotNow
        }
        if (sink.start != GatherStart.Now) {
            // The queue goes back as it was: idle, or with what queued meanwhile on its way.
            nowWrite.free()
            if (stageNext()) sink.gather(batchHead!!, batchCount)
            return NotNow
        }
        nowWrite.take()
        batchHead = nowWrite
        batchCount = 1
        tally.writeCall(1)
        sink.gather(nowWrite, 1)
        return nowWrite.look()
    }

    /** The leading members of the group [writeGroupNow] sends: reused, grown only when a group has more buffers than any before it. */
    private var leads = arrayOfNulls<GroupLead>(INITIAL_LEADS)

    /**
     * [writeNow] for a group: when the link is free, [buffers] (two or more non-empty ones, at most [MAX_BATCH]) leave in
     * one gather with no suspension and no allocation once the writer has seen a group that long. The members are this
     * writer's own reused ones, the last of them its [NowWrite]: it alone answers the caller, and the writes ahead of it
     * are over before it is. Answers as [writeNow] does ([Unit], the [Throwable], the [NowWrite] to wait on); [NotNow],
     * with nothing taken, for any other group or a link not free: then [writeGroup] it.
     */
    fun writeGroupNow(buffers: List<ReadBuffer>): Any {
        var runs = 0
        for (i in 0 until buffers.size) if (buffers[i].remaining() > 0) runs++
        if (runs < 2 || runs > MAX_BATCH) return NotNow
        if (!nowWrite.claim()) return NotNow
        if (leads.size < runs - 1) leads = leads.copyOf(maxOf(runs - 1, leads.size * 2))
        var made = 0
        var previous: PendingWrite? = null
        for (i in 0 until buffers.size) {
            val buffer = buffers[i]
            if (buffer.remaining() == 0) continue
            val member: PendingWrite =
                if (made == runs - 1) {
                    nowWrite.begin(buffer)
                    nowWrite.continuesGroup = true
                    nowWrite
                } else {
                    val lead = leads[made] ?: GroupLead().also { leads[made] = it }
                    lead.begin(buffer)
                    lead.continuesGroup = made > 0
                    lead
                }
            previous?.nextInBatch = member
            previous = member
            made++
        }
        val first = if (runs == 1) nowWrite else leads[0]!!
        if (!queue.start()) {
            nowWrite.free()
            return NotNow
        }
        if (sink.start != GatherStart.Now) {
            nowWrite.free()
            if (stageNext()) sink.gather(batchHead!!, batchCount)
            return NotNow
        }
        var member: PendingWrite? = first
        while (member != null) {
            member.take()
            member = member.nextInBatch
        }
        batchHead = first
        batchCount = runs
        tally.writeCall(runs)
        sink.gather(first, runs)
        return nowWrite.look()
    }

    /** The write of a sink that may defer its gather a turn. */
    private suspend fun writeDeferrable(
        buffer: ReadBuffer,
        total: Int,
    ): Int {
        val write = DeferrableWrite(buffer, resume)
        // Resumed with Unit, not the count, and given up in a catch on the caller's thread, not in a cancellation
        // handler: a boxed count, or the record kotlinx keeps of a handler, would be an allocation on the completing
        // thread per write. A gather skips a write whose caller is already cancelled, as the handler did.
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                write.cont = cont
                write.entry = enter(write, GatherStart.AfterCallersTurn)
                // Deferred: this caller owns the queue and comes straight back to wait out its turn.
                if (write.entry == Entry.Deferred) cont.resumeWith(Result.success(Unit))
            }
        } catch (cancelled: CancellationException) {
            if (write.entry == Entry.Deferred) dropDeferred(write) else cancelledAndOver(write)
            throw cancelled
        }
        if (write.entry == Entry.Deferred) gatherAfterTurn(write)
        return total
    }

    /**
     * The deferred owner's turn: every coroutine its dispatcher already holds runs first (the writers its last gather
     * completed among them) and queues behind it; then one gather carries them all.
     */
    private suspend fun gatherAfterTurn(write: DeferrableWrite) {
        try {
            yield()
        } catch (cancelled: CancellationException) {
            dropDeferred(write)
            throw cancelled
        }
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                write.cont = cont
                startDeferred()
            }
        } catch (cancelled: CancellationException) {
            cancelledAndOver(write)
            throw cancelled
        }
    }

    /**
     * Offers [write]: queued behind a gather in flight, or, on a free link, owning the queue with it staged. Then the
     * gather starts now, or, when the caller can wait as late as [latest] and the sink asks it to, the caller starts it
     * with [startDeferred]. The sink is asked only once this caller owns the queue: its answer is the owner's state.
     */
    @InternalIoApi
    fun enter(
        write: PendingWrite,
        latest: GatherStart,
    ): Entry {
        tally.writeCall(1)
        return when (val offered = queue.offer(write)) {
            Offered.Start -> {
                write.take()
                batchHead = write
                batchCount = 1
                val start =
                    when (latest) {
                        GatherStart.Now -> GatherStart.Now
                        GatherStart.AfterCallersTurn -> sink.start
                    }
                when (start) {
                    GatherStart.Now -> {
                        sink.gather(write, 1)
                        Entry.Started
                    }
                    GatherStart.AfterCallersTurn -> Entry.Deferred
                }
            }
            Offered.Queued -> Entry.Queued
            is Offered.Refused -> {
                if (write.completeAny()) write.failed(offered.cause)
                Entry.Refused
            }
        }
    }

    /** The deferred owner: what queued during its turn joins its staged write, and the gather starts. */
    @InternalIoApi
    fun startDeferred() {
        joinQueued()
        sink.gather(batchHead!!, batchCount)
    }

    /**
     * The deferred owner [write] gave up before its gather started: it leaves the batch with its bytes untouched, as a
     * queued write would, and what queued behind it starts without it (or the queue goes idle).
     */
    internal fun dropDeferred(write: PendingWrite) {
        joinQueued()
        batchHead = write.nextInBatch
        batchCount--
        write.untake()
        if (batchCount > 0 || stageNext()) sink.gather(batchHead!!, batchCount)
    }

    /** Queues [write] (armed, with bytes remaining), or starts a gather with it when the link is free. */
    fun submit(write: PendingWrite) {
        tally.writeCall(1)
        when (val offered = queue.offer(write)) {
            Offered.Start -> {
                write.take()
                batchHead = write
                batchCount = 1
                sink.gather(write, 1)
            }
            Offered.Queued -> Unit
            is Offered.Refused -> if (write.completeAny()) write.failed(offered.cause)
        }
    }

    /** The gather in flight wrote [written] bytes, from the front of its batch. */
    fun gatherDone(written: Long) {
        if (advance(written)) sink.gather(batchHead!!, batchCount)
    }

    /**
     * As [gatherDone], for a sink that writes the next gather itself rather than be called for it: true when a next
     * gather is owed ([stagedFirst], [stagedCount]: the rest of a partly written batch, or what queued meanwhile) and
     * the caller still owns the queue; false when the queue went idle (or closed), after which the caller must not
     * touch this writer's batch again, since the next write may already own it.
     */
    fun advance(written: Long): Boolean {
        var w = batchHead
        var n = batchCount
        var left = written
        while (n > 0) {
            val at = w!!
            val step = minOf(left, at.unsent.toLong()).toInt()
            at.sent += step
            left -= step
            if (at.unsent > 0) break
            val next = at.nextInBatch
            if (at.complete()) at.written()
            w = next
            n--
        }
        if (n > 0) {
            // Partly written: the rest of the same batch goes first, in order.
            tally.shortWrite()
            batchHead = w
            batchCount = n
            return true
        }
        batchHead = null
        return stageNext()
    }

    /** The first write of the gather owed. Only for the queue's owner, after [advance] said one is owed, or in [GatherSink.gather]. */
    val stagedFirst: PendingWrite get() = batchHead!!

    /** How many different callers' writes the [count] writes from [first] are: a group's buffers are their caller's one. */
    fun callersIn(
        first: PendingWrite,
        count: Int,
    ): Int {
        var callers = 0
        var w: PendingWrite? = first
        var n = count
        while (w != null && n-- > 0) {
            if (!w.continuesGroup) callers++
            w = w.nextInBatch
        }
        return callers
    }

    /** How many writes from [stagedFirst] the gather owed carries. */
    val stagedCount: Int get() = batchCount

    /** The gather in flight failed: the link is broken, so every write it holds or owes fails with [cause]. */
    fun gatherFailed(cause: Throwable) {
        failChain(batchHead, batchCount, cause)
        batchHead = null
        batchCount = 0
        failChain(rest, Int.MAX_VALUE, cause)
        rest = null
        failChain(queue.close(cause), Int.MAX_VALUE, cause)
    }

    /** The link closed: writes still queued fail with [cause]; a gather in flight fails through its sink. */
    fun close(cause: Throwable) {
        failChain(queue.close(cause), Int.MAX_VALUE, cause)
    }

    /** Stages the next batch from what is queued: true when one is staged, false when the queue went idle or closed. */
    private fun stageNext(): Boolean {
        while (true) {
            var w = rest
            if (w == null) {
                when (val drained = queue.drain()) {
                    is PendingWrite -> w = drained
                    // Idle: nothing was queued, and the next write starts its own gather. Closed: queued writes failed.
                    else -> return false
                }
            }
            batchHead = null
            batchCount = 0
            append(null, w)
            if (batchCount > 0) return true
        }
    }

    /**
     * Owner only, before writing a staged gather that waited (handed to the loop, or for writability): the writes
     * queued since it was staged join it, up to [MAX_BATCH], so they leave in the same system call. The queue stays
     * busy whatever it held.
     */
    fun joinQueued() {
        if (rest != null) return // the staged gather is already full
        val queued = queue.takeQueued() ?: return
        var tail = batchHead!!
        repeat(batchCount - 1) { tail = tail.nextInBatch!! }
        append(tail, queued)
    }

    /** Takes [from]'s writes, in order, after [tail] (or as a new batch): skipped if their caller gave up; the rest stays in [rest]. */
    private fun append(
        tail: PendingWrite?,
        from: PendingWrite,
    ) {
        var last = tail
        var w: PendingWrite? = from
        while (w != null && batchCount < MAX_BATCH) {
            val next = w.nextInBatch
            // Its caller gave up while it was queued: skipped, its bytes never touched.
            if (w.callerGaveUp) {
                w.cancel()
            } else if (w.take()) {
                if (last == null) batchHead = w else last.nextInBatch = w
                last = w
                batchCount++
            }
            w = next
        }
        rest = w
        last?.nextInBatch = w
    }

    private fun failChain(
        first: PendingWrite?,
        count: Int,
        cause: Throwable,
    ) {
        var w = first
        var n = count
        while (w != null && n > 0) {
            val next = w.nextInBatch
            if (w.completeAny()) w.failed(cause)
            w = next
            n--
        }
    }

    /** What a cancelled caller of this writer's link does before it leaves ([GatherSink.cancelledCaller]). */
    internal val cancelledCaller: CancelledCaller get() = sink.cancelledCaller

    /**
     * Asks the sink to end the gather that holds [write]'s bytes, if one does: for a caller that waits for its write's end
     * by a way of its own, as [NowWrite]'s does.
     */
    internal fun stopGatherOf(write: PendingWrite) {
        if (write.isTaken) sink.takenCancelled()
    }

    /**
     * A caller stopped waiting for [write] (cancelled, or its deadline passed): a write still queued is skipped, its bytes
     * untouched. One whose bytes are in a gather ends it through the sink, and where that gather reads the caller's memory
     * in place the caller leaves only once the gather is over, uncancellably: it is already cancelled, and its next step
     * may free what the kernel reads. The sink's [GatherSink.takenCancelled] ends the gather, so the wait is short.
     */
    @InternalIoApi
    suspend fun giveUp(write: PendingWrite) = cancelledAndOver(write)

    private suspend fun cancelledAndOver(write: PendingWrite) {
        if (write.cancel()) return
        if (!write.isTaken) return
        sink.takenCancelled()
        if (sink.cancelledCaller == CancelledCaller.WaitsForTheGather) withContext(NonCancellable) { write.awaitOver() }
    }

    internal companion object {
        /** IOV_MAX on Linux and Darwin: the most buffers one gather names. */
        const val MAX_BATCH = 1024

        private const val INITIAL_LEADS = 4
    }
}

/**
 * One write's bytes and its place in the queue. Its state moves once from QUEUED to TAKEN (in a gather) or
 * CANCELLED (skipped, bytes never touched), and from TAKEN (or QUEUED, when the link fails) to DONE; [arm] starts a
 * reused one over.
 */
@OptIn(ExperimentalAtomicApi::class)
@InternalIoApi
abstract class PendingWrite : QueueTop() {
    abstract val buffer: ReadBuffer

    /** Bytes this write carries: [buffer]'s remaining when armed. */
    internal var total = 0
        private set

    /** Bytes of it written so far. Owned by whoever holds the queue busy. */
    internal var sent = 0

    /** Where in [buffer] the unsent bytes start: its position when armed plus [sent]. */
    @InternalIoApi
    val unsentFrom: Int get() = start + sent

    @InternalIoApi
    val unsent: Int get() = total - sent

    private var start = 0

    /** All of [buffer]'s bytes were written. Called once, from the completing thread. */
    abstract fun written()

    /** The link failed before all of [buffer] was written. Called once, from the failing thread. */
    abstract fun failed(cause: Throwable)

    /** What was on top when this was pushed: the next older write, or [BusyTop] at the bottom. Set before the push. */
    internal var below: QueueTop = BusyTop

    /** The next write in order once drained from the queue; the queue's own link is [below]. */
    @InternalIoApi
    var nextInBatch: PendingWrite? = null

    /** Set for the second and later buffers of one caller's group: they are that caller's one write, not another writer's. */
    internal var continuesGroup = false

    private val state = AtomicInt(QUEUED)

    @InternalIoApi
    val isTaken: Boolean get() = state.load() == TAKEN

    /** Whether the caller waiting on this write was cancelled: a queued write is then skipped, never taken. */
    @InternalIoApi
    open val callerGaveUp: Boolean get() = false

    /** Ready to submit with [buffer]'s remaining bytes; again, for a reused write, once its last submission is done. */
    fun arm() {
        start = buffer.position()
        total = buffer.remaining()
        sent = 0
        nextInBatch = null
        below = BusyTop
        watcher.store(null)
        state.store(QUEUED)
    }

    internal fun take(): Boolean = state.compareAndSet(QUEUED, TAKEN)

    @InternalIoApi
    fun cancel(): Boolean = state.compareAndSet(QUEUED, CANCELLED)

    /** Taken into a gather that never started: skipped as a cancelled queued write is, its bytes never touched. */
    internal fun untake() {
        state.compareAndSet(TAKEN, CANCELLED)
    }

    internal fun complete(): Boolean = (state.compareAndSet(TAKEN, DONE)).also { if (it) wakeWatcher() }

    /** Ends a write that is queued or taken; a cancelled or done one is left alone. */
    internal fun completeAny(): Boolean =
        (state.compareAndSet(QUEUED, DONE) || state.compareAndSet(TAKEN, DONE)).also { if (it) wakeWatcher() }

    /** Set only by a cancelled caller that waits for its write to be over: a write nobody cancels never allocates it. */
    private val watcher = AtomicReference<CompletableDeferred<Unit>?>(null)

    private fun wakeWatcher() {
        watcher.load()?.complete(Unit)
    }

    /** Suspends until this write is over. */
    internal suspend fun awaitOver() = watchOver().await()

    /**
     * Completes when this write is over. The watcher is published before the state is read, and the state moves to DONE
     * before the watcher is read, so one of the two sees the other: no wake-up is lost.
     */
    @InternalIoApi
    fun watchOver(): CompletableDeferred<Unit> {
        val over = CompletableDeferred<Unit>()
        watcher.store(over)
        if (state.load() == DONE) over.complete(Unit)
        return over
    }

    private companion object {
        const val QUEUED = 0
        const val TAKEN = 1
        const val CANCELLED = 2
        const val DONE = 3
    }
}

/**
 * How a [PackingWriter] resumes a suspended caller. An interface, not a lambda: a lambda's generic parameters would box
 * the [Result] on the completing thread for every write.
 */
@InternalIoApi
fun interface WriterResume {
    fun resume(
        cont: CancellableContinuation<Unit>,
        result: Result<Unit>,
    )
}

/** A [PackingWriter.write] caller's write: resumes the caller with the bytes written or the failure. */
private open class SuspendedWrite(
    override val buffer: ReadBuffer,
    private val resume: WriterResume,
) : PendingWrite() {
    /** Set before the write is submitted, in the suspension that waits for it. */
    lateinit var cont: CancellableContinuation<Unit>

    init {
        arm()
    }

    override val callerGaveUp: Boolean get() = cont.isCancelled

    override fun written() = resume.resume(cont, Result.success(Unit))

    override fun failed(cause: Throwable) = resume.resume(cont, Result.failure(cause))
}

/** The caller waiting on a group of writes: resumed once, by the group's last write. */
private class GroupWait(
    val resume: WriterResume,
) {
    lateinit var cont: CancellableContinuation<Unit>
    lateinit var last: PendingWrite
}

/** A member of [PackingWriter.writeGroupNow]'s group ahead of the last: reused; the last one answers the caller. */
private class GroupLead : PendingWrite() {
    override var buffer: ReadBuffer = ReadBuffer.EMPTY_BUFFER
        private set

    fun begin(bytes: ReadBuffer) {
        buffer = bytes
        arm()
    }

    override fun written() = Unit

    override fun failed(cause: Throwable) = Unit
}

/** One buffer of a group: only the last one, written or failed, answers the caller. */
private class GroupMember(
    override val buffer: ReadBuffer,
    private val group: GroupWait,
) : PendingWrite() {
    init {
        arm()
    }

    override val callerGaveUp: Boolean get() = group.cont.isCancelled

    override fun written() {
        if (this === group.last) group.resume.resume(group.cont, Result.success(Unit))
    }

    override fun failed(cause: Throwable) {
        if (this === group.last) group.resume.resume(group.cont, Result.failure(cause))
    }
}

/** A write whose caller may wait out a turn before its gather starts: the immediate path never makes one. */
private class DeferrableWrite(
    buffer: ReadBuffer,
    resume: WriterResume,
) : SuspendedWrite(buffer, resume) {
    /** What [PackingWriter.enter] made of it: set and read by its caller only. */
    var entry = Entry.Queued
}

/** The queue's top: idle, busy with nothing queued, the newest queued write (each pointing below), or closed. */
@InternalIoApi
sealed class QueueTop

internal object IdleTop : QueueTop()

internal object BusyTop : QueueTop()

internal class ClosedTop(
    val cause: Throwable,
) : QueueTop()

/** What [PackingQueue.offer] made of a write. */
internal sealed interface Offered {
    /** The link was idle and is now busy with this write: the caller starts the gather. */
    data object Start : Offered

    /** A gather is in flight; this write goes in a later one. */
    data object Queued : Offered

    class Refused(
        val cause: Throwable,
    ) : Offered
}

/**
 * The lock-free core of [PackingWriter]: a stack of queued writes whose top also says whether a gather is in flight.
 * Idle with writes queued cannot be represented, which is what rules out the lost wake-up.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class PackingQueue {
    private val top = AtomicReference<QueueTop>(IdleTop)

    fun offer(write: PendingWrite): Offered {
        while (true) {
            when (val t = top.load()) {
                IdleTop -> if (top.compareAndSet(IdleTop, BusyTop)) return Offered.Start
                is ClosedTop -> return Offered.Refused(t.cause)
                BusyTop, is PendingWrite -> {
                    write.below = t
                    if (top.compareAndSet(t, write)) return Offered.Queued
                }
            }
        }
    }

    /**
     * [offer] for writes that must stay together: [first] .. [last] are linked newest to oldest through [PendingWrite.below]
     * ([last] newest), and [first] gets what was on top. One compare-and-set, so no other write lands between them.
     */
    fun offerChain(
        first: PendingWrite,
        last: PendingWrite,
    ): Offered {
        while (true) {
            when (val t = top.load()) {
                IdleTop -> if (top.compareAndSet(IdleTop, BusyTop)) return Offered.Start
                is ClosedTop -> return Offered.Refused(t.cause)
                BusyTop, is PendingWrite -> {
                    first.below = t
                    if (top.compareAndSet(t, last)) return Offered.Queued
                }
            }
        }
    }

    /** Makes an idle queue busy: whether it was, and the caller now starts the gather. */
    fun start(): Boolean = top.compareAndSet(IdleTop, BusyTop)

    /**
     * By the busy owner: everything queued, oldest first (linked by [PendingWrite.nextInBatch]); or [IdleTop] when
     * nothing was, and the queue is idle now; or the [ClosedTop].
     */
    fun drain(): QueueTop {
        while (true) {
            when (val t = top.load()) {
                BusyTop -> if (top.compareAndSet(BusyTop, IdleTop)) return IdleTop
                is ClosedTop -> return t
                IdleTop -> error("drain() without owning the queue")
                is PendingWrite -> if (top.compareAndSet(t, BusyTop)) return reverse(t)
            }
        }
    }

    /**
     * By the busy owner, keeping the queue busy: everything queued, oldest first; null when nothing was, or it closed
     * (its writes then failed in [close]).
     */
    fun takeQueued(): PendingWrite? {
        while (true) {
            when (val t = top.load()) {
                BusyTop, is ClosedTop -> return null
                IdleTop -> error("takeQueued() without owning the queue")
                is PendingWrite -> if (top.compareAndSet(t, BusyTop)) return reverse(t)
            }
        }
    }

    /** Closes the queue for good. Answers the writes that were queued, oldest first, for the caller to fail. */
    fun close(cause: Throwable): PendingWrite? =
        when (val t = top.exchange(ClosedTop(cause))) {
            is PendingWrite -> reverse(t)
            IdleTop, BusyTop, is ClosedTop -> null
        }

    private fun reverse(newest: PendingWrite): PendingWrite {
        var older: QueueTop = newest
        var fifo: PendingWrite? = null
        while (older is PendingWrite) {
            val next = older.below
            older.nextInBatch = fifo
            fifo = older
            older = next
        }
        return fifo!!
    }
}
