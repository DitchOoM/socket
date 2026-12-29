@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.stream

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Queue
import com.ditchoom.io.loop.pool.LongQueue
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.NO_STREAM_COUNT
import com.ditchoom.quic.quiche.STREAM_COUNT_ACKED
import com.ditchoom.quic.quiche.STREAM_COUNT_SENT
import com.ditchoom.quic.quiche.STREAM_COUNT_WRITTEN
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/** Whether a connection's send queues hold anything quiche has not taken: bytes, a FIN, or a sending call still at work. */
internal enum class Untaken { None, Some }

/** Whether every queue that is over has said what it held, or a thread is about to. */
internal enum class Endings { AllIn, UnderWay }

/** The reports that wait until every queue that is over is in the book ([SendBook.awaits]), latest first. */
internal sealed interface ReaderLink {
    data object End : ReaderLink

    class Waiting(
        val reader: Runnable,
        val after: ReaderLink,
    ) : ReaderLink
}

/** What a queue that is over still owed: bytes, or our FIN, which writes had been told is taken and quiche never got. */
internal sealed interface DropLink {
    data object End : DropLink
}

/** Where the bytes of a [Dropped] were when they were given up. */
internal enum class DroppedFrom {
    /** In the stream's queue. */
    Queue,

    /** In quiche as 0-RTT, which the server rejected, and not sent a second time. */
    Rejected,
}

/** [left] bytes of [stream] are given up, which quiche does not hold; it had, or has, [taken] others. [after] is what was given up before. */
internal class Dropped(
    val stream: QuicStreamId,
    val taken: Long,
    val left: Long,
    val from: DroppedFrom,
    val after: DropLink,
) : DropLink

/** Whether quiche's counts of a stream that is over were read. */
internal sealed interface Had {
    data object NotRead : Had
}

internal inline fun DropLink.forEach(each: (Dropped) -> Unit) {
    var link = this
    while (link is Dropped) {
        each(link)
        link = link.after
    }
}

/** quiche's counts of a stream's send side, kept from before quiche let the stream go. */
internal class Counted(
    val stream: QuicStreamId,
    val written: Long,
    val sent: Long,
    val acked: Long,
) : Had

/** What is kept of one stream that is over: what its queue, or a rejected 0-RTT, dropped, and what quiche had of it. */
@Confined
internal class Lost {
    var drops: DropLink = DropLink.End
        private set
    var had: Had = Had.NotRead
        private set

    fun dropped(one: Dropped) {
        drops = Dropped(one.stream, one.taken, one.left, one.from, drops)
    }

    fun counted(one: Counted) {
        had = one
    }
}

/**
 * The one book of what a connection's writes were told is taken: how much quiche has not got yet, which any thread writes and
 * reads, and, inside the connection, what quiche had of each stream that is over while its peer had not acknowledged all of it.
 * A graceful close's flush, the close's report and the flight recording all read it.
 *
 * A sending call [begins] before it looks at the connection's close point and is [accepted] once it queued: a close stores its
 * point before it reads [untaken], so either the call sees the point and is refused, or the close sees the call and waits.
 *
 * What a stream left undelivered is kept until the connection ends, for the [MOST_KEPT] latest streams, each with all there is of
 * it: a connection that lost more reports those, and is never reported as clean.
 */
@Queue
internal class SendBook {
    /** Bytes and FINs queued and not taken, plus [AT_WORK] for each sending call that has not said yet what it queued. */
    private val open = AtomicLong(0L)
    private val drops = AtomicReference<DropLink>(DropLink.End)

    /** The threads in the middle of [ending] a queue, and the reports that wait for them. */
    private val endings = AtomicInt(0)
    private val readers = AtomicReference<ReaderLink>(ReaderLink.End)

    // ---- the senders, any thread ----

    /** A sending call starts, before it looks whether the connection still takes bytes. */
    fun begins() {
        open.fetchAndAdd(AT_WORK).let { }
    }

    /** The call that [begins] queued [bytes], or none. */
    fun accepted(bytes: Long) {
        open.fetchAndAdd(bytes - AT_WORK).let { }
    }

    /** A call under way asked for our FIN. */
    fun finAsked() {
        open.incrementAndFetch().let { }
    }

    fun untaken(): Untaken = if (open.load() == 0L) Untaken.None else Untaken.Some

    // ---- the queues ----

    /** quiche took [bytes] of a queue. */
    fun taken(bytes: Int) {
        open.fetchAndAdd(-bytes.toLong()).let { }
    }

    /** quiche took our FIN, or a reset of ours took its place. */
    fun finOver() {
        open.decrementAndFetch().let { }
    }

    /** Any thread: [stream]'s queue is over, and quiche had [taken] of its bytes and never gets the [left] after them. */
    fun dropped(
        stream: QuicStreamId,
        taken: Long,
        left: Long,
    ) {
        keep(stream, taken, left, DroppedFrom.Queue)
        open.fetchAndAdd(-left).let { }
    }

    /** Any thread: a call queued [left] bytes in a queue that closed meanwhile, and is told so: they are nobody's to report. */
    fun refused(left: Long) {
        open.fetchAndAdd(-left).let { }
    }

    /** Any thread: [end] ends a queue and puts what it held into the book. It runs no code of the application but the memory's own free. */
    inline fun <R> ending(end: () -> R): R {
        endingBegins()
        try {
            return end()
        } finally {
            endingDone()
        }
    }

    fun endingBegins() {
        endings.incrementAndFetch().let { }
    }

    fun endingDone() {
        if (endings.decrementAndFetch() != 0) return
        tellReaders()
    }

    private fun tellReaders() {
        var link = readers.exchange(ReaderLink.End)
        while (link is ReaderLink.Waiting) {
            // Another ending may have begun before this reader came: then it waits for that one.
            if (endings() == Endings.AllIn) link.reader.run() else awaits(link.reader)
            link = link.after
        }
    }

    /** Whether no thread is in the middle of an [ending]. */
    fun endings(): Endings = if (endings.load() == 0) Endings.AllIn else Endings.UnderWay

    /**
     * Any thread, once the connection ended and told every queue: [reader] is run, once, when each queue some other thread was ending is in the
     * book too. That is a few steps of those threads, never a sending call, whose encoder may itself be what waits for the report.
     */
    fun awaits(reader: Runnable) {
        while (true) {
            val before = readers.load()
            if (readers.compareAndSet(before, ReaderLink.Waiting(reader, before))) break
        }
        // The last ending may have looked for readers just before.
        if (endings() == Endings.AllIn) tellReaders()
    }

    /** Any thread: [stream] is over, not by a reset of ours, with our FIN asked for after its [taken] bytes and never given to quiche. */
    fun finDropped(
        stream: QuicStreamId,
        taken: Long,
    ) {
        keep(stream, taken, 0L, DroppedFrom.Queue)
        finOver()
    }

    private fun keep(
        stream: QuicStreamId,
        taken: Long,
        left: Long,
        from: DroppedFrom,
    ) {
        while (true) {
            val before = drops.load()
            if (drops.compareAndSet(before, Dropped(stream, taken, left, from, before))) return
        }
    }

    // ---- inside the connection ----

    /** By stream, the one that last lost something at the end. */
    private val lost = LinkedHashMap<Long, Lost>()

    /** Streams whose entry is gone and whose bytes or FIN quiche still held then, oldest first. */
    private val finishing = LongQueue()

    // What [look] read last.
    private var seen = NO_STREAM_COUNT
    private var written = 0L
    private var sent = 0L
    private var acked = 0L

    /** quiche may let [stream] go in the call that follows, and its counts with it: they are read first. */
    fun look(
        io: StreamIo,
        stream: QuicStreamId,
    ) {
        val taken = io.sendCount(stream, STREAM_COUNT_WRITTEN)
        if (taken == NO_STREAM_COUNT) return
        seen = stream.id
        written = taken
        sent = io.sendCount(stream, STREAM_COUNT_SENT)
        acked = io.sendCount(stream, STREAM_COUNT_ACKED)
    }

    /** Of the bytes of [stream] sent as 0-RTT, which the server rejected, [again] were sent once more and [left] are not. */
    fun rejected(
        stream: QuicStreamId,
        again: Long,
        left: Long,
    ) {
        if (left > 0L) keep(stream, again, left, DroppedFrom.Rejected)
    }

    /** Whether an entry is gone whose bytes quiche may still hold. */
    fun hasFinishing(): Boolean = finishing.isNotEmpty()

    /** Our side of [stream] is being reset, or the peer stopped it: what quiche had of it is kept unless all of it was acknowledged. */
    fun cut(
        io: StreamIo,
        stream: QuicStreamId,
    ) {
        look(io, stream)
        collectDrops()
        if (seen != stream.id || acked >= written) return
        lostOf(stream).counted(Counted(stream, written, sent, acked))
    }

    /** What is kept of [stream], now the latest; past [MOST_KEPT] streams the oldest goes, whole. */
    private fun lostOf(stream: QuicStreamId): Lost {
        val kept = lost.remove(stream.id) ?: Lost()
        if (lost.size == MOST_KEPT) lost.remove(lost.keys.first())
        lost[stream.id] = kept
        return kept
    }

    /** The entry of [stream] goes with our FIN given to quiche, which may still have to deliver it. Two older ones are looked at, so the list keeps to those quiche holds. */
    fun finished(
        io: StreamIo,
        stream: QuicStreamId,
    ) {
        repeat(minOf(finishing.size, 2)) {
            val older = finishing.takeOldest()
            if (io.sendCount(QuicStreamId(older), STREAM_COUNT_WRITTEN) != NO_STREAM_COUNT) finishing.addLast(older)
        }
        if (io.sendCount(stream, STREAM_COUNT_WRITTEN) != NO_STREAM_COUNT) finishing.addLast(stream.id)
    }

    /** Inside, or any thread once the connection ended: every queue that ended owing something. */
    inline fun forEachDropped(each: (Dropped) -> Unit) {
        for (one in kept()) one.drops.forEach(each)
        notCollected().forEach(each)
    }

    fun kept(): Collection<Lost> = lost.values

    fun notCollected(): DropLink = drops.load()

    /** Inside: what quiche had of the streams that were cut. */
    inline fun forEachCounted(each: (Counted) -> Unit) {
        for (one in kept()) {
            when (val had = one.had) {
                is Counted -> each(had)
                is Had.NotRead -> Unit
            }
        }
    }

    fun forEachFinishing(each: (QuicStreamId) -> Unit) {
        repeat(finishing.size) {
            val id = finishing.takeOldest()
            finishing.addLast(id)
            each(QuicStreamId(id))
        }
    }

    private fun collectDrops() {
        var link = drops.exchange(DropLink.End)
        while (link is Dropped) {
            lostOf(link.stream).dropped(link)
            link = link.after
        }
    }

    companion object {
        /** More than the bytes of any connection's queues. */
        private const val AT_WORK = 1L shl 48

        /** The most streams the book keeps an account of that are over and were not delivered whole. */
        const val MOST_KEPT = 256
    }
}
