@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.trace

import com.ditchoom.socket.testkit.trace.TraceEvent
import com.ditchoom.socket.testkit.trace.TraceSink
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.nanoseconds

/**
 * A connection's trace sink whose application sink is [bind]ed after the connection has started recording. Events
 * emitted before then are held in order and reach the sink first, once it is bound. At most [capacity] events are held;
 * past that the oldest are evicted, and the sink receives one [TraceEvent.Drop] of type [OffLoopTraceSink.OVERFLOW_TYPE]
 * saying how many before its next event. Once [refuse]d, what is held is let go and later events are not kept.
 *
 * One drainer at a time calls the sink, either the emitting thread or the thread that binds it, so the sink sees events in
 * the order they were emitted. An emitter that finds another drainer at work returns at once, never waiting on the sink.
 */
internal class LateTraceSink(
    capacity: Int = DEFAULT_HELD,
) : TraceSink {
    private val binding = AtomicReference<Binding>(Binding.Pending)
    private val draining = AtomicBoolean(false)
    private val evicted = AtomicLong(0)
    private val lastEvictedAt = AtomicLong(0)
    private val held =
        Channel<TraceEvent>(capacity, BufferOverflow.DROP_OLDEST) { gone ->
            evicted.addAndFetch(1)
            lastEvictedAt.store(gone.at.inWholeNanoseconds)
        }

    override fun emit(event: TraceEvent) {
        held.trySend(event)
        drain()
    }

    /** Hands every held event, then every later one, to [sink]. */
    fun bind(sink: TraceSink) {
        binding.store(Binding.Bound(sink))
        drain()
    }

    /** Lets go of what is held: no sink will come. */
    fun refuse() {
        binding.store(Binding.Refused)
        drain()
    }

    private fun drain() {
        while (true) {
            val now = binding.load()
            when (now) {
                Binding.Pending -> return
                is Binding.Bound, Binding.Refused -> Unit
            }
            if (!draining.compareAndSet(expectedValue = false, newValue = true)) return
            while (true) {
                val next = held.tryReceive().getOrNull() ?: break
                deliver(now, next)
            }
            draining.store(false)
            // An emit that queued its event after the last receive, while this drainer still held the claim, drained
            // nothing: look once more.
            if (held.isEmpty) return
        }
    }

    private fun deliver(
        now: Binding,
        event: TraceEvent,
    ) {
        when (now) {
            Binding.Pending, Binding.Refused -> Unit
            is Binding.Bound -> {
                val lost = evicted.exchange(0)
                if (lost > 0) {
                    call(
                        now.sink,
                        TraceEvent.Drop(
                            at = lastEvictedAt.load().nanoseconds,
                            type = OffLoopTraceSink.OVERFLOW_TYPE,
                            message = "$lost trace event(s) dropped: more were recorded than are held before the sink arrived",
                        ),
                    )
                }
                call(now.sink, event)
            }
        }
    }

    /** A sink that fails loses that event, not the events after it. */
    private fun call(
        sink: TraceSink,
        event: TraceEvent,
    ) {
        try {
            sink.emit(event)
        } catch (_: Throwable) {
            Unit
        }
    }

    /** Whether the application's sink has arrived. */
    private sealed interface Binding {
        data object Pending : Binding

        class Bound(
            val sink: TraceSink,
        ) : Binding

        data object Refused : Binding
    }

    companion object {
        /** Events a connection holds while its sink has yet to arrive. */
        const val DEFAULT_HELD = 1024
    }
}
