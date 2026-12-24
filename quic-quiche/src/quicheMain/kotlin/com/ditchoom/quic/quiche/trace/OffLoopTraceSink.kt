@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.trace

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndUpdate
import kotlin.time.Duration

/**
 * Hands every trace event to the application's sink **off the transport's threads**.
 *
 * A [TraceSink] is application code, and the transport never runs application code on its own threads: a connection's events are recorded
 * on its event loop, which serves other connections too. So [emit] only queues the event on [delivery] and returns. The application's sink
 * has a [TraceLane], whose coroutine makes a datagram's text and calls it, so a sink may block without stalling any connection.
 *
 * **Order.** A connection's events reach its sink in the order they were queued, and so do those of all connections that gather in one
 * memory and record to one sink. Their times are no such order: each connection counts from its own origin, and an event is stamped before
 * it is queued.
 *
 * **A sink that falls behind loses the oldest events, never the newest, and is told how many** before its next event, or once nothing
 * waits for it where none follows ([Losses]). The count is exact, and [flush] does not return before the word. The word stands where the events
 * are missing, but for those lost before they were sorted: as one thread lets go of an event while another sorts the next, it may come an event
 * early or late, and before all that is held for a sink that is not there yet. A word the sink throws back goes with its next one; none
 * follows, and it is not said again.
 */
internal class OffLoopTraceSink(
    private val delivery: TraceDeliveryQueue,
) : LateRecorderSink {
    /** One whose sink is there already. */
    constructor(sink: TraceSink, delivery: TraceDeliveryQueue) : this(delivery) {
        answer.store(FactoryAnswer.Sink(sink))
    }

    /** What the application's factory answered. */
    val answer = AtomicReference<FactoryAnswer>(FactoryAnswer.NotYet)

    /** Where the events go once they are sorted. The sorting's to set. */
    val seat = AtomicReference<Seat>(Seat.Waits())

    /** Whether the connection may still record. The sorting's own. */
    var connection = Connection.Live

    /** Which close of the queue's connections its own was, counted from one. The sorting's own. */
    var closed = 0L

    /** The events that never got as far as a lane. */
    val unsorted = Losses()

    /** The parts in the memory whose holders record here. */
    private val holders = AtomicInt(1)

    /** One more holder; false, and none, once the last let go: a connection is over once. */
    fun hold(): Boolean = holders.fetchAndUpdate { if (it == 0) 0 else it + 1 } != 0

    /** The connection is over once the last holder let go. */
    fun letGo() {
        if (holders.addAndFetch(-1) == 0) delivery.ended(this)
    }

    override fun bind(sink: TraceSink) = answered(FactoryAnswer.Sink(sink))

    override fun refuse() = answered(FactoryAnswer.NoSink)

    /** The first answer stands. */
    private fun answered(with: FactoryAnswer) {
        if (answer.compareAndSet(FactoryAnswer.NotYet, with)) delivery.lookAt(this)
    }

    override fun emit(event: TraceEvent) = delivery.enqueue(Sorted.Event(this, event))

    /** Each is queued as a copy, its text made where the sink is called. */
    override fun datagrams(peer: PathKey): DatagramTrace {
        val from = Queued.Datagrams(this, peer)
        return DatagramTrace { direction, atNanos, bytes, offset, length ->
            delivery.enqueue(from, direction, atNanos, bytes, offset, length)
        }
    }

    override fun hurry() = delivery.hurry()

    override suspend fun flush(bound: Duration): Boolean = delivery.flush(this, bound)
}

/** What became of the application's trace factory for one connection. */
internal sealed interface FactoryAnswer {
    data object NotYet : FactoryAnswer

    class Sink(
        val sink: TraceSink,
    ) : FactoryAnswer

    data object NoSink : FactoryAnswer
}

/** Where a connection's events go. */
internal sealed interface Seat {
    /** Its sink is not there yet: they wait in [held]. */
    class Waits : Seat {
        val held = ArrayDeque<Sorted>()
    }

    /** Its sink's lane, found as the sink came. */
    class At(
        val lane: TraceLane,
    ) : Seat

    /** Its factory threw: nobody will hear what is recorded. */
    data object Nobody : Seat
}

internal enum class Connection {
    Live,
    Over,

    /** Over, and no close waits any more: nothing is held for a factory that has not answered by then. */
    LongOver,
}
