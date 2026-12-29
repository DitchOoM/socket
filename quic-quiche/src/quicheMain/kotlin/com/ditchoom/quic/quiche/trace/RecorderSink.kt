@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.trace

import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.core.conn.hex
import com.ditchoom.quic.quiche.toTracePath
import com.ditchoom.trace.TraceDirection
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** Where a [QuicTraceRecorder] puts what it records. As written here, everything is in the application's sink before the recorder goes on. */
internal interface RecorderSink : TraceSink {
    /** Where a connection to [peer] records its datagrams. */
    fun datagrams(peer: PeerKey): DatagramTrace {
        val path = peer.toTracePath()
        return DatagramTrace { direction, atNanos, bytes, offset, length ->
            val at = atNanos.nanoseconds
            val hex = bytes.hex(offset, length)
            emit(
                when (direction) {
                    TraceDirection.Out -> TraceEvent.DgramOut(at, length.bytes, path, hex)
                    TraceDirection.In -> TraceEvent.DgramIn(at, length.bytes, path, hex)
                },
            )
        }
    }

    /** What waits goes to the application's sink without gathering more. Never waits. */
    fun hurry() = Unit

    /**
     * Suspends until what was recorded before is in the application's sink, or lost and told of, for at most [bound]; whether it is. Called on
     * a thread that all closes share, so it never calls the application's sink itself.
     */
    suspend fun flush(bound: Duration = FLUSH_BOUND): Boolean = true

    companion object {
        /** How long a connection's end waits for its trace to reach a slow sink. */
        val FLUSH_BOUND: Duration = 5.seconds
    }
}

/** A [RecorderSink] whose application sink comes after the connection has begun to record, or never. */
internal interface LateRecorderSink : RecorderSink {
    /** Hands every event so far, then every later one, to [sink]. */
    fun bind(sink: TraceSink)

    /** Lets go of what waits: no sink will come. Nothing where one came. */
    fun refuse()
}

/**
 * The events an application's sink did not get, evicted before their turn or thrown back by it, and the one [TraceEvent.Drop] that says how
 * many. Any thread [add]s; everything else is for whoever calls the sink, one at a time.
 */
@Published
internal class Losses {
    private val untold = AtomicLong(0)
    private val lastAt = AtomicLong(0)

    /** Losses whose word the sink threw back too: they go with the next one. */
    private var unheard = 0L

    /** Whether the sink was not told of a loss. False again only once it was. */
    val any: Boolean get() = untold.load() > 0L

    /** When the event lost last was recorded. */
    val lastNanos: Long get() = lastAt.load()

    /** [count] events are lost, the last recorded at [atNanos]; whether they are the first that the sink was not told of. */
    fun add(
        atNanos: Long,
        count: Long = 1L,
    ): Boolean {
        lastAt.store(atNanos)
        return untold.fetchAndAdd(count) == 0L
    }

    /** How many events the sink was not told of. */
    val count: Long get() = untold.load()

    /** [lost] of them are told by who calls this, who is the only one to. */
    fun take(lost: Long) {
        untold.addAndFetch(-lost).let { }
    }

    /** Calls [sink] with [event], after the word of what is missing before it. An event thrown back is lost. */
    fun handOn(
        sink: TraceSink,
        event: TraceEvent,
    ) {
        tell(sink, event.at)
        if (!took(sink, event)) add(event.at.inWholeNanoseconds)
    }

    /** Tells [sink] what it was not told, at the time of the last event lost, but never after [next], the event it comes before. */
    fun tell(
        sink: TraceSink,
        next: Duration = Duration.INFINITE,
    ) {
        val lost = untold.load()
        if (lost + unheard == 0L) return
        val word =
            TraceEvent.Drop(
                at = minOf(lastAt.load().nanoseconds, next),
                type = OVERFLOW_TYPE,
                message = "${lost + unheard} trace event(s) dropped: the sink fell behind, or threw",
            )
        unheard = if (took(sink, word)) 0L else unheard + lost
        untold.addAndFetch(-lost).let { }
    }

    /** A throw out of a sink, a cancellation too, is the sink's own: nothing here suspends. */
    private fun took(
        sink: TraceSink,
        event: TraceEvent,
    ): Boolean =
        try {
            sink.emit(event)
            true
        } catch (_: Throwable) {
            false
        }

    companion object {
        /** The [TraceEvent.Drop.type] of the word that events were lost. */
        const val OVERFLOW_TYPE = "com.ditchoom.quic.quiche.trace.OffLoopTraceSink.Overflow"
    }
}
