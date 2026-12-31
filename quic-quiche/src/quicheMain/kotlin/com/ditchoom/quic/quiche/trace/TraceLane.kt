@file:OptIn(ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.trace

import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.core.conn.ArenaRead
import com.ditchoom.quic.quiche.core.conn.FlightArena
import com.ditchoom.quic.quiche.toTracePath
import com.ditchoom.trace.TraceDirection
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.nanoseconds

/** An event that waits in a [TraceLane] for its turn. */
internal sealed class Sorted(
    /** Who recorded it, and when. */
    val from: OffLoopTraceSink,
    val atNanos: Long,
) {
    /** Which event of its lane it is, counted from one, the lost ones too. The lane's to set, before it can be taken out. */
    var number = 0L

    /** How many events of its recorder were lost, and not told of yet, when it was the oldest that waited to be sorted. */
    var lostBefore = 0L

    /** What its sink is called with. */
    abstract fun event(payloads: FlightArena): TraceEvent

    /** An event that is no datagram, as it was recorded. */
    class Event(
        from: OffLoopTraceSink,
        private val event: TraceEvent,
    ) : Sorted(from, event.at.inWholeNanoseconds),
        Queued {
        override fun event(payloads: FlightArena): TraceEvent = event
    }

    /** A datagram whose bytes start at [start] in the queue's memory. Its text is made when its turn comes. */
    class Datagram(
        private val by: Queued.Datagrams,
        private val direction: TraceDirection,
        atNanos: Long,
        private val start: Long,
        private val length: Int,
    ) : Sorted(by.sink, atNanos) {
        override fun event(payloads: FlightArena): TraceEvent {
            val path = by.peer.toTracePath()
            val at = atNanos.nanoseconds
            return when (val read = payloads.hex(start, length)) {
                is ArenaRead.Hex ->
                    when (direction) {
                        TraceDirection.Out -> TraceEvent.DgramOut(at, length.bytes, path, read.text)
                        TraceDirection.In -> TraceEvent.DgramIn(at, length.bytes, path, read.text)
                    }
                is ArenaRead.Overwritten -> TraceEvent.DgramOverwritten(at, direction, length.bytes, path)
            }
        }
    }
}

/** What is in all lanes of one queue together. */
internal class LaneTotals(
    /** Runs whenever a lane's coroutine ends with all of its own heard. */
    val rested: (TraceLane) -> Unit,
) {
    private val waits = AtomicLong(0)
    private val lanes = AtomicInt(0)

    /** Events that wait for their turn. */
    val waiting: Long get() = waits.load()

    /** Lanes that have some. */
    val waitingLanes: Int get() = lanes.load()

    /** One more waits in a lane that has [inLane] now. */
    fun put(inLane: Long) {
        waits.addAndFetch(1).let { }
        if (inLane == 1L) lanes.addAndFetch(1).let { }
    }

    fun left(inLane: Long) {
        waits.addAndFetch(-1).let { }
        if (inLane == 0L) lanes.addAndFetch(-1).let { }
    }
}

/**
 * What one sink of the application is still to hear, in order, and the one coroutine at a time that calls it.
 *
 * One thread at a time, the queue's sorting, puts events in and takes the oldest away. Only the coroutine calls the sink. It ends once nothing
 * waits, or after [TURN] events, and starts again behind the other lanes that wait for a thread.
 */
@Published
internal class TraceLane(
    val sink: TraceSink,
    private val payloads: FlightArena,
    private val all: LaneTotals,
    /** Has the sorting start the coroutine when it has put in what it has. */
    private val start: (Turn) -> Unit,
    /** Starts it again, from its own end. */
    private val again: (Turn) -> Unit,
) {
    private val entries = Channel<Sorted>(Channel.UNLIMITED)
    private val waits = AtomicLong(0)

    /** The events that came, the lost ones too, each counted once it can be taken out. */
    private val came = AtomicLong(0)

    /** When the event lost last was recorded. */
    private val lostAt = AtomicLong(0)

    /** How many events, from the oldest on, were heard, or lost and told of. */
    private val settled = MutableStateFlow(0L)
    private val calling = AtomicReference(Calling.Not)

    /** The connections that record to the sink and are not over. The sorting's to count. */
    val connections = AtomicInt(0)

    /** The sorting's own: the latest close of a connection that has events here, by [OffLoopTraceSink.closed]. */
    var closed = 0L

    /** The caller's own: how many events it has met, and what it owes the sink a word of. */
    private var met = 0L
    private val losses = Losses()

    /** Events that wait for their turn. */
    val waiting: Long get() = waits.load()

    /** Whether the sink heard, or was told of, everything that came: it is not called again before more does. */
    val heardAll: Boolean get() = settled.value >= came.load()

    /** Whether no connection uses it, and its sink has not taken what is there. */
    val isLeft: Boolean get() = connections.load() == 0 && !heardAll && calling.load() != Calling.Over

    /** Its sink is never called again, nor held for its turn; false where it is being called now, or has nothing to hear. */
    fun letGo(): Boolean = calling.compareAndSet(Calling.Waits, Calling.Over).also { gone -> if (gone) calls.place.cancel() }

    fun put(entry: Sorted) {
        entry.number = came.load() + 1
        all.put(waits.addAndFetch(1))
        entries.trySend(entry)
        came.addAndFetch(1).let { }
        startCalling()
    }

    /** Here [count] events are missing, the last of them recorded at [atNanos]. */
    fun lost(
        count: Long,
        atNanos: Long,
    ) {
        lostAt.store(atNanos)
        came.addAndFetch(count).let { }
        startCalling()
    }

    /** The oldest event that waits is lost; false where none waits. */
    fun evictOldest(): Boolean {
        val oldest = entries.tryReceive().getOrNull() ?: return false
        all.left(waits.addAndFetch(-1))
        lostAt.store(oldest.atNanos)
        startCalling()
        return true
    }

    /** Suspends until what came before this call was heard, or lost and told of. */
    suspend fun heard() {
        val upTo = came.load()
        settled.first { it >= upTo }
    }

    private fun startCalling(by: (Turn) -> Unit = start) {
        if (calling.compareAndSet(Calling.Not, Calling.Waits)) by(calls)
    }

    private val calls: Turn =
        Turn({ if (calling.compareAndSet(Calling.Waits, Calling.Now)) namedForTraces(::handOn) }, ::ended, ::neverCalled)

    /** Its turn did not come. It asks for the next with the next event, not at once: what refused it would refuse it again. */
    private fun neverCalled() {
        calling.compareAndSet(Calling.Waits, Calling.Not).let { }
    }

    private fun ended() {
        val was = calling.load()
        if (was == Calling.Over || !calling.compareAndSet(was, Calling.Not)) return
        // Whoever put something in, or took something away, just before that started nothing.
        if (heardAll) all.rested(this) else startCalling(again)
    }

    /** An event finds by its number how many were taken away in front of it, whatever the thread that took them has come to. */
    private fun handOn() {
        repeat(TURN) { turn ->
            // Read before it is found that nothing waits: whatever is counted here and is not met then was taken away.
            val soFar = came.load()
            val next = entries.tryReceive().getOrNull()
            val before = if (next == null) soFar else next.number - 1
            if (before > met) {
                losses.add(lostAt.load(), before - met)
                met = before
            }
            if (next == null) {
                losses.tell(sink)
                settled.value = met
                return
            }
            all.left(waits.addAndFetch(-1))
            met++
            losses.handOn(sink, next.event(payloads))
            // The last one is settled once nothing follows it: thrown back, it is lost too, and the sink is still to be told.
            if ((turn + 1) % SETTLE_EVERY == 0) settled.value = met - 1
        }
    }

    /** Whether the coroutine calls the sink, waits for its turn to, or never will again. */
    private enum class Calling { Not, Waits, Now, Over }

    private companion object {
        /** Events a sink hears before another lane may have its thread. */
        const val TURN = 256

        /** Events between two times that whoever waits in [heard] looks: all who wait look at each. */
        const val SETTLE_EVERY = 32
    }
}
