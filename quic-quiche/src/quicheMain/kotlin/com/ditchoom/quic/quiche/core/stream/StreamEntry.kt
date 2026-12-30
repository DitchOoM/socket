package com.ditchoom.quic.quiche.core.stream

import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.life.ConnEnd
import kotlinx.coroutines.Runnable

/** Whether a write or an open waits for room the peer gives. */
internal enum class Backlog { None, Waiting }

/** Where one direction of a stream stands: still open, or ended, and how. The first ending stays. */
internal sealed interface Side {
    data object Open : Side

    /** Ended: nothing more moves this way. */
    sealed interface Ended : Side

    /** Receiving: every byte up to the peer's FIN was read. Sending: our FIN went to quiche. */
    data object Finished : Ended

    /** Receiving: the peer reset its side with [code]. Sending: we reset ours with [code]. */
    class Reset(
        val code: QuicAppErrorCode,
    ) : Ended

    /** Receiving: we told the peer to stop sending. Sending: the peer told us to. */
    data object Stopped : Ended

    /** Receiving only: quiche refused a read of a stream nobody reads; nothing more arrives. */
    data object Refused : Ended

    /**
     * Receiving only: the caller closed without reading to the end. What still arrives is read and dropped, so the
     * peer's writes go on and its credit comes back, until the peer's FIN or reset ends this direction.
     */
    data object Abandoned : Side

    /** A direction of a unidirectional stream this side takes no part in: over from the start. */
    data object NotPart : Ended
}

/** How many of a connection's streams have a read that awaits the peer's [Awaits.Reply], and how many a write that waits for room. */
@Confined
internal class ParkedReads {
    var waiting = 0
        private set

    fun parked() {
        waiting++
    }

    fun left() {
        waiting--
    }

    var writesWaiting = 0
        private set

    fun writeParked() {
        writesWaiting++
    }

    fun writeLeft() {
        writesWaiting--
    }
}

/**
 * One stream, of [shape]: its parked reader and writer, and how far each side got; a direction the shape takes no part
 * in is over from the start. A parked reader is counted in [reads]. Reused for a later stream once this one is spent,
 * so a new stream allocates no entry.
 */
@Confined
internal class StreamEntry(
    id: QuicStreamId,
    shape: StreamShape,
    private val reads: ParkedReads,
) {
    var id: QuicStreamId = id
        private set
    var reader: Waiter = Nobody
        private set

    /** What a pending read of this stream waits for. */
    private var pending = shape.pendingRead()

    /** Counted in [reads] while it is [Awaits.Reply]. */
    private var awaited = Awaits.Nothing
        set(now) {
            if (field == now) return
            field = now
            when (now) {
                Awaits.Reply -> reads.parked()
                Awaits.Nothing -> reads.left()
            }
        }
    var writer: Waiter = Nobody
        private set(now) {
            val was = field
            field = now
            if (was !== Nobody) reads.writeLeft()
            if (now !== Nobody) reads.writeParked()
        }

    /**
     * The send queue of a stream that is not parked as the writer but still holds memory (bytes queued and taken, the
     * queue's open chunk not yet back in the pool): told when the connection ends, which gives that memory back.
     */
    var holder: Waiter = Nobody
        private set
    var received: Side = shape.receiving()
        private set
    var sent: Side = shape.sending()
        private set

    /** Who uses the stream from inside, if one does: told when the connection ends. */
    private var user: StreamUser = StreamUser.Nobody

    fun usedBy(turn: StreamTurn) {
        user = turn
    }

    /** [turn] is done with the stream: nothing of it stays, in whichever slot it is. Another user stays. */
    fun leave(turn: StreamTurn) {
        if (user === turn) user = StreamUser.Nobody
        if (reader.isOf(turn)) noReader()
        if (writer.isOf(turn)) writer = Nobody
    }

    fun user(): StreamUser = user

    /**
     * The stream is spent and nothing waits on it: the entry holds nothing of it from here, however long it waits for the next one. A queue whose
     * FIN went lets its hold go after this, and finds no entry.
     */
    fun rests() {
        noReader()
        writer = Nobody
        holder = Nobody
        user = StreamUser.Nobody
        stopAfterLooking = NoStop
    }

    /** The entry, at rest ([rests]), becomes [stream]'s, of [shape]. */
    fun reuse(
        stream: QuicStreamId,
        shape: StreamShape,
    ): StreamEntry {
        id = stream
        pending = shape.pendingRead()
        received = shape.receiving()
        sent = shape.sending()
        return this
    }

    /** Our side ended [how]; an earlier ending stays. */
    fun sendEnded(how: Side.Ended) {
        if (sent is Side.Open) sent = how
    }

    /** The peer's side ended [how] for us; an earlier ending stays. */
    fun receiveEnded(how: Side.Ended) {
        if (received !is Side.Ended) received = how
    }

    /** The caller will read no more; an ended direction stays ended. */
    fun abandonReceive() {
        if (received is Side.Open) received = Side.Abandoned
    }

    /** What runs once a read that parks finds the stream empty: the stop a session's end asked, kept for a read not yet parked. */
    var stopAfterLooking: Runnable = NoStop
        private set

    /** A session's end asks for [stop] once the stream is found empty. */
    fun askStopAfterLooking(stop: Runnable) {
        stopAfterLooking = stop
    }

    /** The stop asked for is run or no longer wanted. */
    fun stopAfterLookingDone() {
        stopAfterLooking = NoStop
    }

    /** [waiter] is the stream's reader, and waits for [awaits]. */
    fun park(
        waiter: Waiter,
        awaits: Awaits,
    ) {
        reader = waiter
        awaited(awaits)
    }

    /** The one place that says whether a read counts: the reader says whether one is pending, the stream what that waits for. */
    private fun awaited(now: Awaits) {
        awaited =
            when (now) {
                Awaits.Reply -> pending
                Awaits.Nothing -> Awaits.Nothing
            }
    }

    private fun noReader() {
        val was = reader
        reader = Nobody
        awaited = Awaits.Nothing
        was.left()
    }

    fun parkWriter(waiter: Waiter) {
        writer = waiter
    }

    /** [waiter]'s queue still holds memory while it is not parked: the end of the connection tells it. */
    fun holdQueue(waiter: Waiter) {
        holder = waiter
    }

    /** The bytes that wait in the stream's queue while it is parked for room. */
    fun waiting(): Long = writer.accepted()

    /** [waiter]'s queue holds nothing more. */
    fun releaseQueue(waiter: Waiter) {
        if (holder === waiter) holder = Nobody
    }

    /** Clears [waiter] from whichever slot holds it. */
    fun unpark(waiter: Waiter) {
        if (reader === waiter) noReader()
        if (writer === waiter) writer = Nobody
    }

    fun finished() = receiveEnded(Side.Finished)

    /** Retries a parked reader; it goes once it answers [Retry.Settled]. */
    fun wakeReader(table: StreamTable) {
        val now = reader
        val answer = now.retry(table)
        if (reader === now && now !== Nobody) {
            when (answer) {
                Retry.Settled -> noReader()
                Retry.Again -> awaited(Awaits.Reply)
                Retry.Held -> awaited(Awaits.Nothing)
            }
        }
        table.collect(this)
    }

    fun wakeWriter(table: StreamTable) {
        val now = writer
        if (now.retry(table) == Retry.Settled && writer === now) writer = Nobody
        table.collect(this)
    }

    fun endWaiters(end: ConnEnd) {
        val waitingReader = reader
        val waitingWriter = writer
        val holding = holder
        val inside = user
        noReader()
        writer = Nobody
        holder = Nobody
        waitingReader.connectionEnded(end)
        waitingWriter.connectionEnded(end)
        holding.connectionEnded(end)
        when (inside) {
            is StreamTurn -> inside.sink.ended(end)
            is StreamUser.Nobody -> Unit
        }
    }
}

/** [StreamEntry.stopAfterLooking] when nothing was asked. */
internal object NoStop : Runnable {
    override fun run() = Unit
}
