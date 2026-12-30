@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Portion
import com.ditchoom.io.isElapsedBudget
import com.ditchoom.sansio.EngineApi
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
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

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
     * A sink whose callers leave before the gather is over ([CancelledCaller.Leaves]) says [PackingWriter.gatherCopied] once it has its copy.
     */
    fun gather(
        first: PendingWrite,
        count: Int,
    )

    /** The link must end now: a caller whose bytes are in the gather in flight stopped waiting and the write cannot be finished (a deadline passed after bytes left). */
    fun takenCancelled()

    /**
     * A caller whose write is in a gather stopped waiting ([expired]: its deadline passed; else it was cancelled). The write
     * is not withdrawn here: the owner of the gather settles it between its operating-system calls
     * ([PackingWriter.sweepOwned]), a sink that parks its gather on a loop wakes that loop to do it. The default ends the link
     * for an expired deadline (the bytes may be half out), and for a cancel when the gather reads the caller's memory in place
     * ([CancelledCaller.WaitsForTheGather]) and cannot swap it for a copy mid-flight (the kernel's or Node's queue holds views of
     * it, and a peer that never reads would hold the caller for ever); a gather that copied leaves a cancel to the next sweep.
     */
    fun abandoned(expired: Boolean) {
        if (expired || cancelledCaller == CancelledCaller.WaitsForTheGather) takenCancelled()
    }

    /**
     * What a caller whose bytes are in flight does once it stopped waiting and [takenCancelled] ran: a gather that read
     * the caller's memory must be over first, or the caller may free what the kernel is still reading.
     */
    val cancelledCaller: CancelledCaller get() = CancelledCaller.Leaves

    /** Where the copy of a cancelled write's unsent rest lives: the connection's injected factory where the sink has one. */
    val copies: BufferFactory get() = BufferFactory.managed()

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
    /** Once the gather has its copy ([PackingWriter.gatherCopied]), whenever it is over: nothing of the caller's is read any more. */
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
 *
 * What it is given may be a part of a message (a TLS record is), so a write it can make at once never suspends: the turn for the others of
 * the caller's thread is the verb's to give, after a message ([InlineRun]).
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

    /** Callers waiting for the owner to settle their abandoned write: read by the owner to know whether to sweep. */
    private val abandoned = AtomicInt(0)

    /** Whether a caller waits for the owner to settle its abandoned write. */
    @InternalIoApi
    val abandonedPending: Boolean get() = abandoned.load() > 0

    // Owned by whoever holds the queue busy: the starter, then each completion in turn.
    private var batchHead: PendingWrite? = null
    private var batchCount = 0

    /** Taken from the queue, in order, not yet in a gather. */
    private var rest: PendingWrite? = null

    /**
     * Writes all of [buffer]'s remaining bytes, packed with whatever else is owed. Answers how many. Whether [buffer]'s
     * position moved is the sink's: a channel that moves it (NIO) has; otherwise the caller moves it on success. A caller that is given up at a
     * bound asks [asks] what went.
     */
    suspend fun write(
        buffer: ReadBuffer,
        asks: AsksWhatWent = AsksWhatWent.NoOne,
    ): Int {
        val total = buffer.remaining()
        if (total == 0) return 0
        // The immediate path stays in this function: a second suspend function would cost a continuation per write.
        if (sink.mayDefer != GatherStart.Now) return writeDeferrable(buffer, total, asks)
        val write = SuspendedWrite(buffer, resume)
        asks.about(write)
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                write.cont = cont
                submit(write)
            }
        } catch (cancelled: CancellationException) {
            cancelledAndOver(write, cancelled.isElapsedBudget())
            throw cancelled
        }
        return total
    }

    /**
     * Writes all of every buffer's remaining bytes, in order, as ONE gather where the link can make one: the buffers join
     * the queue together, so nothing queued by another writer lands between them, and the sink writes them in one
     * operating-system operation (a short write resumes from the exact byte, across buffer boundaries). Answers how many
     * bytes. A list longer than [MAX_BATCH] non-empty buffers (the vector limit) goes as several gathers, one behind the other, and
     * counts a [WriteTally.split]. Position moves as in [write]: the sink's to say.
     */
    suspend fun writeGroup(
        buffers: List<ReadBuffer>,
        asks: AsksWhatWent = AsksWhatWent.NoOne,
    ): Int {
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
        if (runs == 1) return write(buffers.first { it.remaining() > 0 }, asks)
        if (runs > MAX_BATCH) tally.split()
        val group = GroupWait(resume)
        val members = arrayOfNulls<GroupMember>(runs)
        var made = 0
        for (buffer in buffers) if (buffer.remaining() > 0) members[made++] = BufferMember(buffer, group)
        asks.about(members[runs - 1]!!)
        writeMembers(group, members)
        return total
    }

    /**
     * As [writeGroup], where the sink cannot take some of [buffers] where they lie: [pieces] says which, and puts those, a piece at a time,
     * into one memory it can take. Each piece is put when its gather begins, so one is held however long they are. That memory is the
     * caller's again on return.
     */
    suspend fun writeStaged(
        buffers: List<ReadBuffer>,
        pieces: StagedPieces,
        asks: AsksWhatWent = AsksWhatWent.NoOne,
    ): Int {
        var total = 0
        var count = 0
        for (buffer in buffers) {
            val remaining = buffer.remaining()
            total += remaining
            if (remaining > 0) count += if (pieces.takes(buffer)) (remaining - 1) / pieces.bytes + 1 else 1
        }
        if (count == 0) return 0
        val group = GroupWait(resume)
        val members = arrayOfNulls<GroupMember>(count)
        var made = 0
        for (buffer in buffers) {
            if (buffer.remaining() == 0) continue
            if (!pieces.takes(buffer)) {
                members[made++] = BufferMember(buffer, group)
                continue
            }
            for (at in buffer.position() until buffer.limit() step pieces.bytes) {
                members[made++] = StagedMember(buffer, at, minOf(pieces.bytes, buffer.limit() - at), pieces, group)
            }
        }
        asks.about(members[count - 1]!!)
        writeMembers(group, members)
        return total
    }

    /**
     * As [writeGroup], for a [portion] of a machine's: its memory can be taken back while this waits, behind other writes or for the peer.
     * What waits goes on from a copy then, in its place in the queue, and this returns as if nobody had asked.
     */
    @InternalIoApi
    @OptIn(EngineApi::class)
    suspend fun writePortion(portion: Portion) {
        if (!portion.begin()) return
        val group = GroupWait(resume)
        val members =
            try {
                membersOf(portion.segments, group)
            } catch (e: Throwable) {
                portion.rest()
                throw e
            }
        portion.passTo { letGoOf(members) }
        writeMembers(group, members)
    }

    private fun membersOf(
        buffers: List<ReadBuffer>,
        group: GroupWait,
    ): Array<GroupMember> {
        var runs = 0
        for (i in buffers.indices) if (buffers[i].hasRemaining()) runs++
        var at = 0
        return Array(runs) {
            while (!buffers[at].hasRemaining()) at++
            BufferMember(buffers[at++].unwrapFully(), group)
        }
    }

    /**
     * Another coroutine than the caller of the message [members], which goes on waiting: nothing reads the memory from the return on. A member
     * in no gather goes on from a copy given here; those in one are its owner's, or the sink's that copies what it takes.
     */
    private suspend fun letGoOf(members: Array<GroupMember>) {
        for (member in members) member.goOnFromCopy(sink.copies)
        if (sink.cancelledCaller == CancelledCaller.Leaves) {
            for (member in members) readNoMore(member)
        } else if (members.any { !it.isQueued }) {
            settledByOwner(members[members.size - 1], GaveUp.WANTS_ITS_MEMORY)
        }
    }

    /** One caller's message, whatever number of [members] it has: they enter the queue in one step, and go or stay together. */
    private suspend fun writeMembers(
        group: GroupWait,
        members: Array<out GroupMember?>,
    ) {
        for (i in 1 until members.size) {
            val member = members[i]!!
            val before = members[i - 1]!!
            member.continuesGroup = true
            before.nextInBatch = member
            member.below = before
        }
        group.last = members[members.size - 1]!!
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                group.cont = cont
                submitGroup(members[0]!!, group.last, members.size)
            }
        } catch (cancelled: CancellationException) {
            groupCancelled(members, cancelled.isElapsedBudget())
            throw cancelled
        }
    }

    /**
     * The caller of a group stopped waiting. The first member answers for all: still queued, the whole message stays out. Once it is in a
     * gather the last one speaks for them, as it does when they are over, and the gather's owner settles the message as one ([sweepBatch]).
     * Where the gathers copy, the members in no gather yet go on from copies.
     */
    private suspend fun groupCancelled(
        members: Array<out GroupMember?>,
        expired: Boolean,
    ) {
        val first = members[0]!!
        if (first.cancel() || first.isWithdrawn) return
        if (sink.cancelledCaller == CancelledCaller.WaitsForTheGather) {
            settledByOwner(members[members.size - 1]!!, expired)
            return
        }
        for (member in members) member!!.goOnFromCopy(sink.copies)
        for (member in members) readNoMore(member!!)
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
                // Its caller may have given up already: then it starts no gather, and the queue goes on as after one.
                rest = first
                gather(stageNext())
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

    /**
     * For whoever ends the stream: suspends until every write made before this call is over (written, given back or failed, a cancelled one's
     * rest that goes on from a copy included), and from that moment the link takes no write, so none can be half out as the stream ends: a write
     * made after this call fails with [refusal]. Throws what the writes before failed with while this waited; returns at once on a closed link.
     * A call cancelled while it waits changes nothing.
     */
    suspend fun endAfterWrites(refusal: Throwable) {
        val mark = QueueMark(refusal, resume)
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                mark.cont = cont
                when (queue.offer(mark)) {
                    Offered.Queued -> Unit
                    is Offered.Refused -> resume.resume(cont, Result.success(Unit))
                    Offered.Start -> {
                        endQueue(null, refusal)
                        resume.resume(cont, Result.success(Unit))
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            // Its turn came first: the link takes no more writes, so the end that was asked for goes on.
            if (mark.cancel()) throw cancelled
        }
    }

    /**
     * For a graceful close, once, from any thread: the link takes no more writes, and one with nothing out yet fails with [cause]. A message
     * with a part out goes on to its end; its writer is told as ever. [over] is told once when nothing is left to go, at once on a free link,
     * else by the thread that owns the last gather. A [close] after it ends that wait: [over] may then never be told.
     */
    fun finish(
        cause: Throwable,
        over: LastMessage,
    ) {
        when (val was = queue.finish(FinishingTop(cause, over))) {
            BusyTop -> Unit
            is PendingWrite -> failChain(queue.oldestFirst(was), Int.MAX_VALUE, cause)
            IdleTop, is ClosedTop -> over.gone()
        }
    }

    /** Owner only, between two calls: once the link is finishing, all but a message with a part out fails. */
    private fun keepBegunMessage() {
        val finishing = queue.state()
        if (finishing !is FinishingTop) return
        val head = batchHead ?: rest ?: return
        var after = if (head.nothingOut) head else head.nextInBatch
        var kept = 0
        if (!head.nothingOut) {
            var end: PendingWrite = head
            kept = 1
            while (after != null && after.continuesGroup) {
                end = after
                after = after.nextInBatch
                kept++
            }
            end.nextInBatch = null
        }
        if (batchHead != null) {
            if (kept <= batchCount) {
                batchCount = kept
                rest = null
            }
            if (kept == 0) batchHead = null
        } else if (kept == 0) {
            rest = null
        }
        failChain(after, Int.MAX_VALUE, finishing.cause)
    }

    /** Owner only: the queue is closed with [cause], which its writes fail with. A finish that waited for the owner is over with it. */
    private fun closeOwned(
        cause: Throwable,
        endedInOrder: Boolean = false,
    ) {
        when (val was = queue.closed(cause)) {
            is FinishingTop -> was.over.gone()
            is PendingWrite -> failChain(queue.oldestFirst(was), Int.MAX_VALUE, cause, endedInOrder)
            IdleTop, BusyTop, is ClosedTop -> Unit
        }
    }

    /** Owner only: the link takes no more writes. Those from [behind] on, and those still queued, fail with [refusal]; an end asked for twice is one. */
    private fun endQueue(
        behind: PendingWrite?,
        refusal: Throwable,
    ) {
        failChain(behind, Int.MAX_VALUE, refusal, endedInOrder = true)
        closeOwned(refusal, endedInOrder = true)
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
            gather(stageNext())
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
            if (previous != null) {
                previous.nextInBatch = member
                member.below = previous
            }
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
            gather(stageNext())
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
        asks: AsksWhatWent,
    ): Int {
        val write = DeferrableWrite(buffer, resume)
        asks.about(write)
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
            if (write.entry == Entry.Deferred) dropDeferred(write) else cancelledAndOver(write, cancelled.isElapsedBudget())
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
            cancelledAndOver(write, cancelled.isElapsedBudget())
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
        gather(owed())
    }

    /**
     * The deferred owner [write] gave up before its gather started: it leaves the batch with its bytes untouched, as a
     * queued write would, and what queued behind it starts without it (or the queue goes idle).
     */
    internal fun dropDeferred(write: PendingWrite) {
        joinQueued()
        batchCount--
        batchHead = if (batchCount > 0) write.nextInBatch else null
        write.untake()
        gather(owed())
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
        if (advance(written)) gather(owed())
    }

    /** Owner only: the way [owed] and [stageNext] reach the sink. Without a write in it the queue is no longer the caller's, and nothing is touched. */
    private fun gather(staged: QueueTop) =
        when (staged) {
            is PendingWrite -> sink.gather(staged, batchCount)
            IdleTop, BusyTop, is ClosedTop -> Unit
        }

    /** Owner only: the first write staged, or what [stageNext] answers. */
    private fun owed(): QueueTop = batchHead ?: stageNext()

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
        if (n > 0) tally.shortWrite()
        batchHead = if (n > 0) w else null
        batchCount = n
        // Partly written, or a message longer than its gather: the rest of it goes first, in order, and a close waits for that alone.
        if (n > 0 || rest != null) keepBegunMessage()
        var more = owed() is PendingWrite
        // Between two operating-system calls the owner is the one that may settle a write whose caller gave up.
        while (more && abandoned.load() > 0) {
            if (!swept()) return false
            if (batchCount > 0) break
            more = stageNext() is PendingWrite
        }
        return more
    }

    /** [write] no longer waits to be settled: counted out once, by whoever gets there first (the gather's owner, or its caller leaving). */
    private fun settled(write: PendingWrite) {
        if (write.settleGaveUp()) abandoned.decrementAndFetch().let { }
    }

    /**
     * The owner, parked (the loop owns the staged gather and no call is in progress): settles the writes whose callers gave up.
     * True when a gather is still owed ([stagedFirst], [stagedCount]); false when the queue went idle (or closed), after which
     * the owner must not touch this writer's batch again.
     */
    @InternalIoApi
    fun sweepOwned(): Boolean {
        if (batchHead == null) return false
        if (!swept()) return false
        keepBegunMessage()
        return owed() is PendingWrite
    }

    /**
     * [sweepBatch]: whether this queue is still its owner's. Where there is no memory for a copy, the message can go on neither from the
     * caller's memory nor without it: the link ends, and only this one. Nobody reads the batch any more then, so every caller may leave.
     */
    private fun swept(): Boolean =
        try {
            sweepBatch()
            true
        } catch (none: Throwable) {
            gatherFailed(none)
            sink.takenCancelled()
            false
        }

    /**
     * Owner only, with no call in progress on the batch: a taken message whose caller gave up is settled, all its buffers as one, those in no
     * gather yet included; its last buffer has the caller's word. Nothing of it on the wire: it leaves the queue as if it was never taken. An
     * expired deadline with bytes out ends the link; a cancel is finished from a copy of the
     * unsent rest, so the caller may free its memory and the peer never sees half a message.
     */
    private fun sweepBatch() {
        var before: PendingWrite? = null
        var first = batchHead
        var left = batchCount
        while (left > 0 && first != null) {
            var last: PendingWrite = first
            var lastHere: PendingWrite = first
            var here = 1
            var after = first.nextInBatch
            while (after != null && after.continuesGroup) {
                last = after
                if (here < left) {
                    lastHere = after
                    here++
                }
                after = after.nextInBatch
            }
            val gaveUp = last.gaveUpHow()
            when {
                gaveUp == GaveUp.NO || gaveUp == GaveUp.SETTLED -> before = lastHere
                gaveUp == GaveUp.WANTS_ITS_MEMORY -> {
                    detach(first, last)
                    before = lastHere
                }
                first.nothingOut -> {
                    if (before == null) batchHead = after else before.nextInBatch = after
                    batchCount -= here
                    if (here == left) rest = after
                    settled(last)
                    withdraw(first, last)
                }
                gaveUp == GaveUp.EXPIRED -> {
                    // The link ends, which fails this gather; the caller leaves with the failure, and is told what went.
                    sink.takenCancelled()
                    settled(last)
                    before = lastHere
                }
                else -> {
                    detach(first, last)
                    before = lastHere
                }
            }
            first = after
            left -= here
        }
        if (batchCount == 0) batchHead = null
    }

    /** The message from [first] to [last] goes on from copies of what is unsent, and its caller hears that its memory is free. */
    private fun detach(
        first: PendingWrite,
        last: PendingWrite,
    ) {
        var member: PendingWrite = first
        member.detach(sink.copies)
        while (member !== last) {
            member = member.nextInBatch!!
            member.detach(sink.copies)
        }
        settled(last)
        last.released()
    }

    /** The buffers of one message, from [first] to [last], leave the queue. Each is let go once the next is known: its owner may reuse it at once. */
    private fun withdraw(
        first: PendingWrite,
        last: PendingWrite,
    ) {
        var w = first
        while (true) {
            val next = w.nextInBatch
            val isLast = w === last
            if (!w.cancel()) w.untake()
            w.leftTheQueue()
            w.released()
            if (isLast) return
            w = next!!
        }
    }

    /**
     * The sink has its copy of the gather in flight, and will not read its callers' memory again: one that gave up may leave. By the queue's
     * owner, before the gather can be over. Needed only where the callers leave ([CancelledCaller.Leaves]) and the gather is over later.
     */
    fun gatherCopied() {
        var w = batchHead
        repeat(batchCount) {
            w!!.copied()
            w = w.nextInBatch
        }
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
        closeOwned(cause)
    }

    /** The link closed: writes still queued fail with [cause]; a gather in flight fails through its sink. */
    fun close(cause: Throwable) {
        failChain(queue.close(cause), Int.MAX_VALUE, cause)
    }

    /**
     * Owner only: stages the next batch, from [rest] and then from what is queued, passing over every message whose caller gave up. Answers
     * the first write of it or, when none is left, how the queue is now, idle or closed, and no longer the caller's.
     */
    private fun stageNext(): QueueTop {
        while (true) {
            var w = rest
            if (w == null) {
                when (val drained = queue.drain()) {
                    is PendingWrite -> w = drained
                    // The last message is out, and this owner is the last.
                    is FinishingTop -> return drained.also { it.over.gone() }
                    // Idle: nothing was queued, and the next write starts its own gather. Closed: queued writes failed.
                    IdleTop, BusyTop, is ClosedTop -> return drained
                }
            }
            batchHead = null
            batchCount = 0
            append(null, w)
            val first = batchHead
            if (first != null) return first
        }
    }

    /**
     * Owner only, before writing a staged gather that waited (handed to the loop, or for writability): the writes
     * queued since it was staged join it, up to [MAX_BATCH], so they leave in the same system call. The queue stays
     * busy whatever it held.
     */
    fun joinQueued() {
        if (rest != null) return // the staged gather is already full
        var tail = batchHead ?: return
        val queued = queue.takeQueued() ?: return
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
            // One caller's message goes whole: once its first buffer was taken, the others are.
            if (w.continuesGroup) {
                if (last != null && (w.isAlone || last.isAlone)) break
                w.take()
                if (last == null) batchHead = w else last.nextInBatch = w
                last = w
                batchCount++
                w = next
                continue
            }
            if (w is QueueMark) {
                // It is over once everything before it is: it waits for the batch being made, and then never joins one.
                if (last != null) break
                if (w.completeAny()) {
                    endQueue(next, w.refusal)
                    w.written()
                    rest = null
                    return
                }
                w = next
                continue
            }
            // Its caller gave up while it was queued: skipped, its bytes never touched.
            if (last != null && (w.isAlone || last.isAlone)) break
            if (w.callerGaveUp) w.cancel()
            if (!w.take()) {
                w = next.pastGroup()
                continue
            } else {
                if (last == null) batchHead = w else last.nextInBatch = w
                last = w
                batchCount++
            }
            w = next
        }
        rest = w
        last?.nextInBatch = w
    }

    /** What follows a write that is skipped: its message's other buffers are skipped with it. */
    private fun PendingWrite?.pastGroup(): PendingWrite? {
        var w = this
        while (w != null && w.continuesGroup) w = w.nextInBatch
        return w
    }

    private fun failChain(
        first: PendingWrite?,
        count: Int,
        cause: Throwable,
        endedInOrder: Boolean = false,
    ) {
        var w = first
        var n = count
        while (w != null && n > 0) {
            val next = w.nextInBatch
            if (w.completeAny()) {
                if (endedInOrder && w is QueueMark) {
                    w.written()
                } else {
                    w.failed(cause)
                }
            }
            w = next
            n--
        }
    }

    /** What a cancelled caller of this writer's link does before it leaves ([GatherSink.cancelledCaller]). */
    internal val cancelledCaller: CancelledCaller get() = sink.cancelledCaller

    /**
     * A caller stopped waiting for [write] (cancelled, or its deadline passed: [expired]). A write still queued is skipped, its
     * bytes untouched. One in a gather is settled by the gather's owner (see [sweepBatch]): withdrawn when no byte of it is out,
     * else a cancel lets it finish from a copy of what is unsent (the link goes on, and no half message reaches the wire), and
     * an expired deadline with bytes out ends the link. Where the gather reads the caller's memory in place the caller leaves
     * only once that is settled, uncancellably: it is already cancelled, and its next step may free what the kernel reads. What of the write had
     * left is then its own to say ([PendingWrite.went]): after an expired deadline with a part out the caller ends the link.
     */
    @InternalIoApi
    suspend fun giveUp(
        write: PendingWrite,
        expired: Boolean = true,
    ) = cancelledAndOver(write, expired)

    private suspend fun cancelledAndOver(
        write: PendingWrite,
        expired: Boolean,
    ) {
        if (write.cancel() || !write.isTaken) return
        // The gather goes on from its copy: a write already taken goes out whole.
        if (sink.cancelledCaller == CancelledCaller.Leaves) return readNoMore(write)
        settledByOwner(write, expired)
    }

    /**
     * For a write in a gather whose caller goes on waiting for it, and wants its memory back: the gather goes on from a copy of what is
     * unsent, or has one, and nothing reads the memory from the return on. Does not wait for the peer. [write] is not armed again before.
     */
    internal suspend fun goOnFromCopy(write: PendingWrite) {
        if (sink.cancelledCaller == CancelledCaller.Leaves) return readNoMore(write)
        settledByOwner(write, GaveUp.WANTS_ITS_MEMORY)
    }

    /** Waits, uncancellably, until the thread that took [write] has copied it: a taken write is copied at once, but its memory is read until then. */
    private suspend fun readNoMore(write: PendingWrite) {
        if (!write.isTaken || write.isCopied) return
        val over = write.watchOver()
        withContext(NonCancellable) { over.await() }
    }

    /** Has the gather's owner settle the message [write] speaks for, and waits for it. */
    private suspend fun settledByOwner(
        write: PendingWrite,
        expired: Boolean,
    ) = settledByOwner(write, if (expired) GaveUp.EXPIRED else GaveUp.CANCELLED)

    private suspend fun settledByOwner(
        write: PendingWrite,
        how: Int,
    ) {
        // The watch stands before the flag: the owner settles a flagged write at once, on its own thread, and wakes only who watches by then.
        val over = write.watchOver()
        write.markGaveUp(how)
        abandoned.incrementAndFetch().let { }
        try {
            if (!over.isCompleted) {
                sink.abandoned(how == GaveUp.EXPIRED)
                withContext(NonCancellable) { over.await() }
            }
        } finally {
            settled(write)
        }
    }

    /**
     * For a caller that waits for its write's end by a way of its own, as [NowWrite]'s does: flags [write] as given up, asks the
     * sink to settle it, and answers how the caller leaves.
     */
    internal fun abandonTaken(
        write: PendingWrite,
        expired: Boolean,
    ) {
        write.markGaveUp(if (expired) GaveUp.EXPIRED else GaveUp.CANCELLED)
        abandoned.incrementAndFetch().let { }
        sink.abandoned(expired)
    }

    /** The cancelled caller of [write], settled: it no longer counts as waiting. */
    internal fun settledForCaller(write: PendingWrite) = settled(write)

    internal companion object {
        /** IOV_MAX on Linux and Darwin: the most buffers one gather names. */
        const val MAX_BATCH = 1024

        private const val INITIAL_LEADS = 4
    }
}

/** How a caller gave up on a taken write. */
internal object GaveUp {
    const val NO = 0
    const val CANCELLED = 1
    const val EXPIRED = 2

    /** The gather's owner (or the caller, once it is over) has dealt with it: nothing waits on it any more. */
    const val SETTLED = 3

    /** Its caller waits for it still, and wants its memory back: it goes on from a copy, whatever part of it is out. */
    const val WANTS_ITS_MEMORY = 4
}

/**
 * One write's bytes and its place in the queue. Its state moves once from QUEUED to TAKEN (in a gather) or
 * CANCELLED (skipped, bytes never touched), and from TAKEN (or QUEUED, when the link fails) to DONE; [arm] starts a
 * reused one over.
 */
@OptIn(ExperimentalAtomicApi::class)
@InternalIoApi
abstract class PendingWrite :
    QueueTop(),
    KnowsWhatWent {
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

    /** Where in [buffer] the bytes of a write that goes on from no copy began. */
    internal val startedAt: Int get() = start

    /** Whether this write is the only one of its gather: its memory is made when the gather begins, and one is held at a time. */
    internal open val isAlone: Boolean get() = false

    /** The copy of the unsent rest this write finishes from once its caller was cancelled: [buffer] answers it from then on. */
    internal var detached: ReadBuffer? = null
        private set

    /** Whether the peer has nothing of this write's message: it is the first buffer of one, and no byte of it was written. */
    internal val nothingOut: Boolean get() = sent == 0 && !continuesGroup

    /** The owner: this write goes on from a copy of its unsent rest, and no longer reads its caller's memory. */
    internal fun detach(copies: BufferFactory) {
        if (detached == null) goOnFrom(copyOfUnsent(copies, unsent))
    }

    /** [copy] has the unsent rest from its start. What was sent stays known: a message with a part out never counts as one with none. */
    internal fun goOnFrom(copy: ReadBuffer) {
        copy.position(0)
        copy.setLimit(unsent)
        detached = copy
        start = -sent
        forgetSource()
    }

    /** Nothing reads the caller's memory through this write any more: it is not held either, however long the write itself lives. */
    internal open fun forgetSource() = Unit

    /** [forgetSource], for a write that left the queue with nothing out. */
    internal fun leftTheQueue() = forgetSource()

    /** This write is over: the copies made of it go back to their factory. */
    internal open fun giveBackCopies() {
        detached?.freeIfNeeded()
        // A link reuses its writes: an idle one holds nothing of the message before.
        detached = null
    }

    /** The owner: the caller's memory is no longer read by this write (it left the gather, or goes on from a copy). */
    internal open fun released() = wakeWatcher()

    /**
     * Once the caller that gave up may leave: what of its message, of which this is the last buffer, had left. A buffer is over before its count is
     * read, so the count is the last one.
     */
    override fun went(): Went {
        var left = 0L
        var all = 0L
        var isUnderWay = false
        var wasInAGather = false
        var at = this
        while (true) {
            val now = at.word.load()
            isUnderWay = isUnderWay || now and STATE_MASK == TAKEN || now and STATE_MASK == QUEUED
            wasInAGather = wasInAGather || now and WAS_TAKEN != 0
            left += at.sent
            all += at.total
            if (!at.continuesGroup) break
            at = at.below as PendingWrite
        }
        return when {
            at.isWithdrawn || !wasInAGather -> Went.Nothing
            isUnderWay || left == 0L -> Went.Part(all)
            left == all -> Went.Whole
            else -> Went.Part(left)
        }
    }

    /** Whether the owner took this write back out of its gather: nothing of it was written. */
    internal val isWithdrawn: Boolean get() = state == CANCELLED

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

    /**
     * One atomic word for the whole write, so a write allocates one [AtomicInt] and not two (an atomic is 16 B, and a write is made
     * per operation): the write's state (QUEUED, TAKEN, CANCELLED, DONE) in the low two bits, and in the next three how its caller gave
     * up on it while it was taken (a [GaveUp] value), set by that caller and read by the gather's owner.
     */
    private val word = AtomicInt(QUEUED)

    private val state: Int get() = word.load() and STATE_MASK

    /** Moves the state from [from] to [to], leaving how the caller gave up as it is; false when the state was not [from]. */
    private fun move(
        from: Int,
        to: Int,
    ): Boolean {
        while (true) {
            val now = word.load()
            if (now and STATE_MASK != from) return false
            if (word.compareAndSet(now, (now and STATE_MASK.inv()) or to)) return true
        }
    }

    /** How the caller gave up on this write while it was taken: a [GaveUp] value. */
    internal fun gaveUpHow(): Int = (word.load() ushr GAVE_UP_SHIFT) and GAVE_UP_MASK

    /** The caller gave up on this write, [how] (a [GaveUp] value other than NO and SETTLED). */
    internal fun markGaveUp(how: Int) {
        while (true) {
            val now = word.load()
            if (word.compareAndSet(now, withGaveUp(now, how))) return
        }
    }

    /** Counts this write's give-up as dealt with, once: true for the caller that moved it from given up to SETTLED. */
    internal fun settleGaveUp(): Boolean {
        while (true) {
            val now = word.load()
            val how = (now ushr GAVE_UP_SHIFT) and GAVE_UP_MASK
            if (how == GaveUp.NO || how == GaveUp.SETTLED) return false
            if (word.compareAndSet(now, withGaveUp(now, GaveUp.SETTLED))) return true
        }
    }

    private fun withGaveUp(
        now: Int,
        how: Int,
    ): Int = (now and (GAVE_UP_MASK shl GAVE_UP_SHIFT).inv()) or (how shl GAVE_UP_SHIFT)

    /** Whether the gather that has this write reads a copy of it. */
    internal val isCopied: Boolean get() = word.load() and COPIED != 0

    /** The gather has its copy of this write: a caller that gave up on it may leave. */
    internal fun copied() {
        while (true) {
            val now = word.load()
            if (word.compareAndSet(now, now or COPIED)) break
        }
        wakeWatcher()
    }

    @InternalIoApi
    val isTaken: Boolean get() = state == TAKEN

    /** Whether the caller waiting on this write was cancelled: a queued write is then skipped, never taken. */
    @InternalIoApi
    open val callerGaveUp: Boolean get() = false

    /** A copy of the [length] bytes not written yet, read from the caller's memory. */
    internal open fun copyOfUnsent(
        copies: BufferFactory,
        length: Int,
    ): ReadBuffer = copies.allocate(length.bytes).also { it.set(0, buffer, unsentFrom, length) }

    /** Ready to submit with [buffer]'s remaining bytes; again, for a reused write, once its last submission is done. */
    fun arm() {
        detached = null // [buffer] answers it
        arm(buffer.position(), buffer.remaining())
    }

    /** As [arm], for [length] bytes that will start at [from] in [buffer]. */
    internal fun arm(
        from: Int,
        length: Int,
    ) {
        detached = null
        start = from
        total = length
        sent = 0
        nextInBatch = null
        below = BusyTop
        watcher.store(null)
        word.store(QUEUED)
    }

    internal open fun take(): Boolean = move(QUEUED, TAKEN or WAS_TAKEN)

    internal val isQueued: Boolean get() = state == QUEUED

    @InternalIoApi
    fun cancel(): Boolean = move(QUEUED, CANCELLED)

    /** Taken into a gather that never started: skipped as a cancelled queued write is, its bytes never touched. */
    internal fun untake() {
        move(TAKEN, CANCELLED)
    }

    internal fun complete(): Boolean = move(TAKEN, DONE).also { if (it) over() }

    /** Ends a write that is queued or taken; a cancelled or done one is left alone. */
    internal fun completeAny(): Boolean = (move(QUEUED, DONE) || move(TAKEN, DONE)).also { if (it) over() }

    private fun over() {
        giveBackCopies()
        wakeWatcher()
    }

    /** Set only by a cancelled caller that waits for its write to be over: a write nobody cancels never allocates it. */
    private val watcher = AtomicReference<CompletableDeferred<Unit>?>(null)

    private fun wakeWatcher() {
        watcher.load()?.complete(Unit)
    }

    /** Suspends until this write is over. */
    internal suspend fun awaitOver() = watchOver().await()

    /**
     * Completes when this write is over, or is read from a copy. The watcher is published before the state is read, and the state moves to DONE
     * before the watcher is read, so one of the two sees the other: no wake-up is lost.
     */
    @InternalIoApi
    fun watchOver(): CompletableDeferred<Unit> {
        val over = CompletableDeferred<Unit>()
        watcher.store(over)
        val now = state
        if (now == DONE || now == CANCELLED || isCopied) over.complete(Unit)
        return over
    }

    private companion object {
        const val QUEUED = 0
        const val TAKEN = 1
        const val CANCELLED = 2
        const val DONE = 3
        const val STATE_MASK = 3
        const val GAVE_UP_SHIFT = 2
        const val GAVE_UP_MASK = 7
        const val COPIED = 32

        /** It was in a gather, whatever became of it since. */
        const val WAS_TAKEN = 64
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
    private var source: ReadBuffer,
    private val resume: WriterResume,
) : PendingWrite() {
    override val buffer: ReadBuffer get() = detached ?: source

    /** Set before the write is submitted, in the suspension that waits for it. */
    lateinit var cont: CancellableContinuation<Unit>

    init {
        arm()
    }

    override val callerGaveUp: Boolean get() = cont.isCancelled

    override fun forgetSource() {
        source = ReadBuffer.EMPTY_BUFFER
    }

    override fun written() = resume.resume(cont, Result.success(Unit))

    override fun failed(cause: Throwable) = resume.resume(cont, Result.failure(cause))
}

/** The end of the queue, with no bytes: over once every write before it is, and nothing behind it is written. */
private class QueueMark(
    /** What a write behind it fails with. */
    val refusal: Throwable,
    private val resume: WriterResume,
) : PendingWrite() {
    override val buffer: ReadBuffer get() = ReadBuffer.EMPTY_BUFFER

    lateinit var cont: CancellableContinuation<Unit>

    init {
        arm()
    }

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
    private var source: ReadBuffer = ReadBuffer.EMPTY_BUFFER

    override val buffer: ReadBuffer get() = detached ?: source

    fun begin(bytes: ReadBuffer) {
        source = bytes
        arm()
    }

    override fun forgetSource() {
        source = ReadBuffer.EMPTY_BUFFER
    }

    override fun written() = forgetSource()

    override fun failed(cause: Throwable) = forgetSource()
}

/** One piece of a group: only the last one, written or failed, answers the caller. */
@OptIn(ExperimentalAtomicApi::class)
private abstract class GroupMember(
    private val group: GroupWait,
) : PendingWrite() {
    /** What the cancelled caller gave in place of its own memory while this was queued. */
    private val given = AtomicReference<ReadBuffer?>(null)

    override val callerGaveUp: Boolean get() = group.cont.isCancelled

    /**
     * The cancelled caller: this member, if no gather has it yet, goes on from a copy. The copy is published before the state is looked at
     * again, and the owner looks for it after [take] moved the state: one of the two sees the other. Whoever takes it from here has it, so a
     * member the owner took without the copy is read until its gather has one of its own, and this one goes back.
     */
    fun goOnFromCopy(copies: BufferFactory) {
        if (!isQueued) return
        given.store(copyOfWhole(copies))
        if (!isQueued) giveBackGiven()
    }

    /**
     * All of it, from where it began: nothing of a queued member was sent, and what the owner counts, should it take the member meanwhile, is
     * not read here.
     */
    protected abstract fun copyOfWhole(copies: BufferFactory): ReadBuffer

    private fun giveBackGiven() {
        given.exchange(null)?.freeIfNeeded()
    }

    override fun take(): Boolean {
        val taken = super.take()
        if (taken && given.load() != null) given.exchange(null)?.let { goOnFrom(it) }
        return taken
    }

    /** The copy given while this was queued has it already, if its message goes on from copies before this is taken. */
    override fun copyOfUnsent(
        copies: BufferFactory,
        length: Int,
    ): ReadBuffer = given.exchange(null) ?: readUnsent(copies, length)

    protected open fun readUnsent(
        copies: BufferFactory,
        length: Int,
    ): ReadBuffer = super.copyOfUnsent(copies, length)

    override fun giveBackCopies() {
        super.giveBackCopies()
        if (given.load() != null) giveBackGiven()
    }

    override fun written() {
        if (this === group.last) group.resume.resume(group.cont, Result.success(Unit))
    }

    override fun failed(cause: Throwable) {
        if (this === group.last) group.resume.resume(group.cont, Result.failure(cause))
    }
}

/** One buffer of the caller's. */
private class BufferMember(
    private var source: ReadBuffer,
    group: GroupWait,
) : GroupMember(group) {
    override val buffer: ReadBuffer get() = detached ?: source

    override fun copyOfWhole(copies: BufferFactory): ReadBuffer = copies.allocate(total.bytes).also { it.set(0, source, startedAt, total) }

    override fun forgetSource() {
        source = ReadBuffer.EMPTY_BUFFER
    }

    init {
        arm()
    }
}

/** The [length] bytes of [source] at [from], which [pieces] puts into the memory it is gathered from. */
private class StagedMember(
    private var source: ReadBuffer,
    private val from: Int,
    private val length: Int,
    private val pieces: StagedPieces,
    group: GroupWait,
) : GroupMember(group) {
    private var put: ReadBuffer? = null

    override val buffer: ReadBuffer get() = detached ?: put ?: pieces.put(source, from, length).also { put = it }

    override val isAlone: Boolean get() = true

    override fun forgetSource() {
        source = ReadBuffer.EMPTY_BUFFER
    }

    init {
        arm(0, length)
    }

    override fun readUnsent(
        copies: BufferFactory,
        length: Int,
    ): ReadBuffer = copies.allocate(length.bytes).also { it.set(0, source, from + sent, length) }

    override fun copyOfWhole(copies: BufferFactory): ReadBuffer = copies.allocate(length.bytes).also { it.set(0, source, from, length) }
}

/** How a message whose memory a link cannot take is put into memory it can ([PackingWriter.writeStaged]). */
@InternalIoApi
interface StagedPieces {
    /** Whether [buffer] is one the sink cannot take where it lies. */
    fun takes(buffer: ReadBuffer): Boolean

    /** The most one piece has. */
    val bytes: Int

    /** Puts the [length] bytes of [source] at [from], read by index, over the piece before, and answers them ready to be read from position 0. */
    fun put(
        source: ReadBuffer,
        from: Int,
        length: Int,
    ): ReadBuffer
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

internal open class ClosedTop(
    val cause: Throwable,
) : QueueTop()

/** Closed to new writes, while the message with a part out goes on: the owner that finds nothing left to go tells [over]. */
internal class FinishingTop(
    cause: Throwable,
    val over: LastMessage,
) : ClosedTop(cause)

/** Who a graceful close waits for ([PackingWriter.finish]). */
@InternalIoApi
fun interface LastMessage {
    /** Nothing is left to go: every message that began is out whole, or the link failed. On the thread that found it; must not block. */
    fun gone()
}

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

    fun isIdle(): Boolean = top.load() === IdleTop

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

    /** [close], where [end] is told by the busy owner: what was on top before. A queue closed already stays as it is. */
    fun finish(end: FinishingTop): QueueTop {
        while (true) {
            val t = top.load()
            if (t is ClosedTop || top.compareAndSet(t, end)) return t
        }
    }

    /** What is on top now: a [FinishingTop] waits for the busy owner. */
    fun state(): QueueTop = top.load()

    /** What was queued below [newest], oldest first. */
    fun oldestFirst(newest: PendingWrite): PendingWrite = reverse(newest)

    /** Closes the queue for good. Answers the writes that were queued, oldest first, for the caller to fail. */
    fun close(cause: Throwable): PendingWrite? =
        when (val t = closed(cause)) {
            is PendingWrite -> reverse(t)
            IdleTop, BusyTop, is ClosedTop -> null
        }

    /** [close], answering what was on top: a [FinishingTop] among it is over with the link. */
    fun closed(cause: Throwable): QueueTop = top.exchange(ClosedTop(cause))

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
