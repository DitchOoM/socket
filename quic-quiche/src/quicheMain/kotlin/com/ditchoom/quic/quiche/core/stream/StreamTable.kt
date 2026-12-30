package com.ditchoom.quic.quiche.core.stream

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.io.loop.pool.LongObjectMap
import com.ditchoom.io.loop.pool.LongQueue
import com.ditchoom.io.loop.pool.LongSet
import com.ditchoom.quic.AbortKind
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.DiscardWhy
import com.ditchoom.quic.Doer
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheStreamIter
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.life.Written
import com.ditchoom.quic.quiche.core.observe.abortedWithoutCode
import com.ditchoom.quic.quiche.core.observe.opened
import kotlinx.coroutines.Runnable

/**
 * A connection's streams: entries by id, operations waiting to write, opens waiting for the peer's stream credit, and
 * the streams the peer opened that nobody has been told of yet. Inside the connection only.
 *
 * quiche lets a stream go only once the application touches it after both directions are over: a read that meets
 * the peer's FIN or reset, or a write or capacity query on a stream the peer stopped. Until then the peer's stream
 * credit stays spent, so every stream quiche reports readable or writable is touched here, whether or not a caller
 * waits on it; what arrives on a stream nobody will read is read into a loop's [DrainSlot] and dropped.
 */
@Confined
internal class StreamTable(
    private val q: QuicheConnRef,
    val io: StreamIo,
    private val role: QuicRole,
    drains: FixedPool<DrainSlot>,
    early: EarlyCopy,
    val book: SendBook,
) {
    private val drain = StreamDrain(io, drains)

    /** The streams with a read that awaits the peer's reply. */
    val reads = ParkedReads()

    /** What [unpark] finds for a stream that has no entry: nothing waits on it. */
    private val absent = StreamEntry(QuicStreamId(0L), StreamShape.LocalBidirectional, reads)

    private val entries = LongObjectMap(absent)

    /** Entries of spent streams, which [entry] gives the next streams: a lookup allocates nothing and boxes no id. */
    private val spare = ArrayList<StreamEntry>()

    private val writeWaiters = LongSet()
    private val incoming = LongQueue()
    private val peerOpened = PeerOpened(role)
    private var opened: Long = 0L

    /** The opens of each kind, and those waiting for the peer's credit. */
    val opens = OpenLanes(q, role)

    var state: Streams = Streams.Open(StreamSend(q, io, early))
        private set

    /** The coroutine steps that run inside this connection, once one was asked to. */
    var steps: InsideSteps = InsideSteps.None
        private set

    /** Monotonic: received data handed to a parked reader, and streams the peer opened, counted as they are found. */
    var handedUp = 0L
        private set

    fun entry(id: QuicStreamId): StreamEntry {
        val held = entries.getOrDefault(id.id, absent)
        if (held !== absent) return held
        val shape = shapeOf(id, role)
        val made = if (spare.isEmpty()) StreamEntry(id, shape, reads) else spare.removeAt(spare.size - 1).reuse(id, shape)
        return made.also { entries[id.id] = it }
    }

    /** [lane] runs this connection's inside steps from here on. */
    fun runSteps(lane: RunsInside) {
        steps = lane
    }

    /** [id]'s entry, or one that says nothing of any stream when it has none; none is made. */
    fun entryOf(id: QuicStreamId): StreamEntry = entries.getOrDefault(id.id, absent)

    /** Whether [entry] is a stream's, and not what [entryOf] answers for one that has none. */
    fun isEntry(entry: StreamEntry): Boolean = entry !== absent

    /** Whether [id] names a stream that is spent: one this side opened or was told of, whose entry was let go. */
    fun isSpent(id: QuicStreamId): Boolean {
        if (entries.containsKey(id.id)) return false
        val shape = shapeOf(id, role)
        return when (shape.opener()) {
            Opener.Peer -> true
            Opener.Local -> id.id < opens.lane(shape.kind()).next
        }
    }

    /**
     * [waiter] is [id]'s reader and waits for [awaits]. A spent stream has no entry and none is made: neither an arrival nor the connection's end
     * would reach [waiter], so the caller ends it in [gone].
     */
    inline fun park(
        id: QuicStreamId,
        waiter: Waiter,
        awaits: Awaits,
        gone: () -> Unit,
    ) {
        val entry = entryOf(id)
        if (!isEntry(entry)) return gone()
        entry.park(waiter, awaits)
    }

    /** [waiter] is [id]'s writer; a spent stream has none, and [gone] ends [waiter], as in [park]. */
    inline fun parkWriter(
        id: QuicStreamId,
        waiter: Waiter,
        gone: () -> Unit,
    ) {
        val entry = entryOf(id)
        if (!isEntry(entry)) return gone()
        entry.parkWriter(waiter)
    }

    /** Clears [waiter] from [id]'s entry, if the stream still has one. */
    fun unpark(
        id: QuicStreamId,
        waiter: Waiter,
    ) {
        val entry = entries.getOrDefault(id.id, absent)
        entry.unpark(waiter)
        collect(entry)
    }

    /**
     * The peer told us to stop sending on [id]: our side ended. quiche answered the STOP_SENDING with the RESET_STREAM
     * RFC 9000 §3.5 asks for when it read it, so nothing is sent here.
     */
    fun stopped(id: QuicStreamId) {
        if (entries.getOrDefault(id.id, absent).sent is Side.Open) {
            io.facts.abortedWithoutCode(id.id, AbortKind.Stop, Doer.Peer, AbortWhy.PeerAsked)
        }
        book.cut(io, id)
        sendEnded(id, Side.Stopped)
    }

    /**
     * The peer stopped [id] while no write of it waits: the queue that still holds memory is told, or its open chunk would stay out
     * for good once the stream is spent. The code is quiche's answer to one more send, or 0 once it let the stream go.
     */
    private fun queueStopped(id: QuicStreamId) {
        val holder = entryOf(id).holder
        if (holder !== Nobody) {
            holder.stoppedByPeer(
                when (val sender = senderOfWritten()) {
                    is Streams.Open -> sender.send.send(id, 0L, 0, WriteEnd.More).peer()
                    is Sender.Refused -> QuicAppErrorCode(0L)
                },
            )
        }
        stopped(id)
    }

    /**
     * Our side of [id] ends with a reset that carries [code], because of [why]: what quiche had of it is in the book first. Whoever asked for the
     * reset, the queue that still holds memory is told here, before a spent stream goes.
     */
    fun resetSend(
        id: QuicStreamId,
        code: QuicAppErrorCode,
        why: AbortWhy,
    ) {
        book.cut(io, id)
        io.shutdown(id, ShutdownSide.Write, code.value, why)
        entries.getOrDefault(id.id, absent).holder.resetByUs()
        sendEnded(id, Side.Reset(code))
    }

    /** Before a call on quiche that says whether the peer stopped [id]: with the peer's side over too, quiche lets the stream go in it. */
    fun mayGo(id: QuicStreamId) {
        val entry = entries.getOrDefault(id.id, absent)
        if (if (entry === absent) book.hasFinishing() else entry.received is Side.Ended) book.look(io, id)
    }

    /** Stops reading [id] with [code]: what arrived is dropped, and the peer, unless its side ended, is told to stop. */
    fun stopReading(
        id: QuicStreamId,
        code: QuicAppErrorCode,
        why: AbortWhy = AbortWhy.AppAsked,
    ) {
        val entry = entries.getOrDefault(id.id, absent)
        if (entry === absent || entry.received !is Side.Open) return
        when (val side = drain.drop(id, DiscardWhy.ReadingStopped)) {
            is Side.Ended -> entry.receiveEnded(side)
            is Side.Open, is Side.Abandoned -> {
                io.shutdown(id, ShutdownSide.Read, code.value, why)
                entry.receiveEnded(Side.Stopped)
            }
        }
        collect(entry)
    }

    /**
     * Inside: the stream's parked read is woken to look at what quiche holds, as an arrival would wake it, and takes it. Only
     * when it found nothing is [nothing] run (the stop). A read that has begun and not parked yet looks when it parks: [nothing]
     * is kept for it. No stop comes before the stream was found empty.
     */
    fun looked(
        id: QuicStreamId,
        nothing: Runnable,
    ) {
        val entry = entries.getOrDefault(id.id, absent)
        if (entry === absent || entry.received !is Side.Open) return nothing.run()
        entry.askStopAfterLooking(nothing)
        if (entry.reader === Nobody) return
        entry.wakeReader(this)
        // Found empty only by a read that waits: a reader with no read out has looked at nothing, and what quiche holds for the
        // stream (bytes, the FIN) is for the read that comes; that read runs the stop if it finds the stream empty.
        if (entry.reader !== Nobody && entry.reader.waitsForBytes()) {
            entry.stopAfterLookingDone()
            nothing.run()
        }
    }

    fun forEachEntry(each: (StreamEntry) -> Unit) = entries.forEachValue(each)

    /** How many streams hold an entry: the live ones. */
    fun liveStreams(): Int = entries.size

    /** The reader parked on [id], without making an entry for a stream that has none. */
    fun readerOf(id: QuicStreamId): Waiter = entries.getOrDefault(id.id, absent).reader

    /** The writer parked on [id], without making an entry for a stream that has none. */
    fun writerOf(id: QuicStreamId): Waiter = entries.getOrDefault(id.id, absent).writer

    /** [waiter] no longer waits to write [id]: its park, if it left one, is let go, and a spent stream with it. */
    fun writerSettled(
        id: QuicStreamId,
        waiter: Waiter,
    ) {
        val entry = entries.getOrDefault(id.id, absent)
        if (entry === absent) return
        if (entry.writer === waiter) entry.unpark(waiter)
        writeWaiters.remove(id.id)
        collect(entry)
    }

    /** [turn] is done with its stream: nothing of it waits here any more, and a spent stream goes. */
    fun leave(turn: StreamTurn) {
        val entry = entries.getOrDefault(turn.stream.id, absent)
        if (entry === absent) return
        if (entry.writer.isOf(turn)) writeWaiters.remove(turn.stream.id)
        entry.leave(turn)
        collect(entry)
    }

    /** [waiter]'s queue for [id] holds memory while it is parked nowhere: the stream's end tells it. On a spent stream nothing would, and [gone] ends it. */
    inline fun holdQueue(
        id: QuicStreamId,
        waiter: Waiter,
        gone: () -> Unit,
    ) {
        val entry = entryOf(id)
        if (!isEntry(entry)) return gone()
        entry.holdQueue(waiter)
    }

    /** [waiter]'s queue for [id] holds nothing more. */
    fun releaseQueue(
        id: QuicStreamId,
        waiter: Waiter,
    ) = entries.getOrDefault(id.id, absent).releaseQueue(waiter)

    /** A read met the end of the peer's side of [id], [how]. The entry stays for the reader, who says what becomes of it; none is made. */
    fun readTheEnd(
        id: QuicStreamId,
        how: Side.Ended,
    ) {
        val entry = entries.getOrDefault(id.id, absent)
        if (entry !== absent) entry.receiveEnded(how)
    }

    /** [collect] for [id]'s entry, if the stream still has one. */
    fun collect(id: QuicStreamId) = collect(entries.getOrDefault(id.id, absent))

    /** Our side of [id] ended [how]: our FIN went, we reset it, or the peer stopped it. */
    fun sendEnded(
        id: QuicStreamId,
        how: Side.Ended,
    ) {
        val entry = entries.getOrDefault(id.id, absent)
        if (entry === absent) return
        entry.sendEnded(how)
        collect(entry)
    }

    /** The peer's side of [id] ended for us [how]: its FIN was read, it reset its side, or we stopped it. */
    fun receiveEnded(
        id: QuicStreamId,
        how: Side.Ended,
    ) {
        val entry = entries.getOrDefault(id.id, absent)
        if (entry === absent) return
        entry.receiveEnded(how)
        collect(entry)
    }

    /**
     * Lets [entry] go once its stream is spent: both directions ended, however each did (a direction this side has no
     * part in is [Side.NotPart] from the start), and nothing waits on it. The table then holds only live streams, so it
     * does not grow with every stream ever opened.
     */
    fun collect(entry: StreamEntry) {
        if (entry === absent || entry.reader !== Nobody || entry.writer !== Nobody) return
        if (entry.received !is Side.Ended || entry.sent !is Side.Ended) return
        // A seated stream's user may have ended it in the very call this comes after.
        if (entryOf(entry.id) !== entry) return
        entries.remove(entry.id.id)
        if (entry.sent is Side.Finished) book.finished(io, entry.id)
        entry.rests()
        spare.add(entry)
    }

    /** Asks for [stream]'s writer to be retried once quiche says it can take bytes. */
    fun wantWritable(stream: QuicStreamId) {
        writeWaiters.add(stream.id)
    }

    /** The opens of both kinds that wait for the peer's credit. */
    fun opensWaiting(): Int = opens.waits()

    /** Whether a write or an open is parked until the peer gives room. */
    fun backlog(): Backlog = if (opensWaiting() > 0 || writeWaiters.isNotEmpty()) Backlog.Waiting else Backlog.None

    /** Whether an operation is parked until the peer answers: an open at its stream limit, a read, or a write. */
    fun waitsOnPeer(): Boolean {
        if (opensWaiting() > 0 || writeWaiters.isNotEmpty()) return true
        var parked = false
        entries.forEachValue { parked = parked || it.reader !== Nobody || it.writer !== Nobody }
        return parked
    }

    /**
     * Opens the next stream of [kind]: a zero-length send makes quiche create it (a read on a stream quiche has not
     * created answers INVALID_STREAM_STATE), which is also where the peer's limit of that kind shows. At the limit the
     * id is not spent.
     */
    fun tryOpen(
        kind: StreamKind,
        send: StreamSend,
    ): Opened {
        val lane = opens.lane(kind)
        if (send.send(QuicStreamId(lane.next), 0L, 0, WriteEnd.More).code() == QUICHE_ERR_STREAM_LIMIT) return Opened.AtLimit
        val id = lane.spend()
        entry(id)
        io.facts.opened(id.id, Doer.Us)
        opened = id.id
        return Opened.Opened
    }

    /** The stream the last [tryOpen] that answered [Opened.Opened] created. */
    fun lastOpened(): QuicStreamId = QuicStreamId(opened)

    /** Retries what quiche's readable and writable streams, and the peer's stream credit of each kind, let go on. */
    fun wake() {
        val readable = q.api.connReadable(q.handle)
        if (!readable.isExhausted) wakeReaders(readable)
        wakeWriters()
        opens.wake(this)
    }

    private fun wakeReaders(readable: QuicheStreamIter) {
        try {
            while (q.api.streamIterNextId(readable).fold(end = { false }, stream = { readable(it) })) Unit
        } finally {
            q.api.streamIterFree(readable)
        }
    }

    /** The oldest stream the peer opened that has not been handed up yet. */
    inline fun takeIncoming(each: (QuicStreamId) -> Unit) = incomingIds().drain { each(QuicStreamId(it)) }

    @PublishedApi
    internal fun incomingIds(): LongQueue = incoming

    /**
     * The close point of a close ending with [end]: no stream accepts data from here; a parked write or open is refused. What a
     * stream's queue took before goes on to quiche, or is dropped, as [written] says.
     */
    fun closePoint(
        end: ConnEnd,
        written: Written,
    ) {
        val open = state
        if (open !is Streams.Open) return
        if (written == Written.Dropped) open.send.dropReplay(book)
        state =
            Streams.Closing(
                end,
                when (written) {
                    Written.Delivered -> open
                    Written.Dropped -> Sender.Refused(SendRefusal.PastClose(end))
                },
            )
        writeWaiters.clear()
        val writing = ArrayList<StreamEntry>()
        entries.forEachValue { if (it.writer !== Nobody) writing.add(it) }
        for (entry in writing) entry.wakeWriter(this)
        opens.refuseAll(this)
    }

    /** Whether bytes or a FIN that writes were told is taken are not in quiche yet: in a stream's queue, or in a replay of rejected 0-RTT. */
    fun holdsWritten(): Boolean =
        when (val sender = senderOfWritten()) {
            is Streams.Open -> book.untaken() == Untaken.Some || sender.send.replaying() == Replaying.Behind
            is Sender.Refused -> false
        }

    /** The connection ended with [end]: every waiting operation fails with it, and so does every later one. */
    fun endAll(end: ConnEnd) {
        if (state is Streams.Ended) return
        state = Streams.Ended(end)
        entries.forEachValue { it.endWaiters(end) }
        opens.endAll(end)
    }

    private fun readable(id: QuicStreamId): Boolean {
        val entry = entries.getOrDefault(id.id, absent)
        when {
            entry !== absent -> arrived(entry)
            peerOpened.firstSight(id) == Sight.First -> {
                entry(id)
                io.facts.opened(id.id, Doer.Peer)
                incoming.addLast(id.id)
                handedUp++
            }
            // A spent stream quiche still holds: what arrived after its entry went (the peer's reset after we stopped
            // reading it) is read, so quiche lets it go.
            else -> drain.drop(id, DiscardWhy.NobodyReads)
        }
        return true
    }

    /** Something arrived on [entry]'s stream: its reader takes it, or, when nobody will read it, it is dropped. */
    private fun arrived(entry: StreamEntry) {
        if (entry.reader !== Nobody) handedUp++
        if (entry.reader !== Nobody || entry.received is Side.Open) return entry.wakeReader(this)
        when (val side = drain.drop(entry.id, if (entry.received is Side.Abandoned) DiscardWhy.Abandoned else DiscardWhy.NobodyReads)) {
            is Side.Ended -> entry.receiveEnded(side)
            is Side.Open, is Side.Abandoned -> Unit
        }
        collect(entry)
    }

    /**
     * The caller closed [id] without reading it to the end: what arrived is read and dropped now, and what arrives
     * later as it comes, until the peer's FIN or reset; the peer is not told to stop.
     */
    fun abandon(id: QuicStreamId) {
        val entry = entries.getOrDefault(id.id, absent)
        if (entry === absent) return
        entry.abandonReceive()
        arrived(entry)
    }

    /**
     * Hands out every stream quiche marked writable: a parked writer retries; a stream nobody writes is asked its
     * capacity, which is how a stream the peer stopped ends our side and, once over, leaves quiche. A stream still
     * replaying a rejected 0-RTT's bytes hands quiche those first, and its writer waits until they are in.
     */
    private fun wakeWriters() {
        while (true) {
            val next = q.api.connStreamWritableNext(q.handle)
            if (next < 0L) return
            writable(QuicStreamId(next))
        }
    }

    private fun writable(id: QuicStreamId) {
        when (val sender = senderOfWritten()) {
            is Streams.Open -> if (sender.send.resume(id) == Replaying.Behind) return
            is Sender.Refused -> Unit
        }
        // The waiter may have left with its entry (our reset let it go): an entry made now would stay for good.
        if (writeWaiters.remove(id.id)) return entries.getOrDefault(id.id, absent).let { if (it !== absent) it.wakeWriter(this) }
        mayGo(id)
        // Only the question here: a send, an empty one too, makes quiche list the stream again, and this walk would not end.
        if (io.capacity(id) != QUICHE_ERR_STREAM_STOPPED.toLong()) return
        when (val user = entryOf(id).user()) {
            is StreamTurn -> user.stoppedByPeer()
            is StreamUser.Nobody -> queueStopped(id)
        }
    }
}
