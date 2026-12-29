@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.trace

import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A connection's trace sink whose application sink is [bind]ed after the connection has started recording. Events
 * emitted before then are held in order and reach the sink first, once it is bound. At most [capacity] events are held;
 * past that the oldest are evicted, and the sink is told of its [Losses]. Once [refuse]d, what is held is let go and later events are not kept.
 *
 * One drainer at a time calls the sink, either the emitting thread or the thread that binds it, so the sink sees events in
 * the order they were emitted. An emitter that finds another drainer at work returns at once, never waiting on the sink.
 */
internal class LateTraceSink(
    capacity: Int = DEFAULT_HELD,
) : LateRecorderSink {
    private val binding = AtomicReference<Binding>(Binding.Pending)
    private val draining = AtomicBoolean(false)
    private val losses = Losses()
    private val held =
        Channel<TraceEvent>(capacity, BufferOverflow.DROP_OLDEST) { gone ->
            losses.add(gone.at.inWholeNanoseconds)
        }

    override fun emit(event: TraceEvent) {
        held.trySend(event)
        drain()
    }

    override fun bind(sink: TraceSink) {
        binding.store(Binding.Bound(sink))
        drain()
    }

    override fun refuse() {
        binding.compareAndSet(Binding.Pending, Binding.Refused).let { }
        drain()
    }

    private fun drain() {
        while (true) {
            val now = binding.load()
            if (now is Binding.Pending) return
            if (!draining.compareAndSet(expectedValue = false, newValue = true)) return
            while (true) {
                val next = held.tryReceive().getOrNull() ?: break
                if (now is Binding.Bound) losses.handOn(now.sink, next)
            }
            // An event the sink threw back may have been the last.
            if (now is Binding.Bound) losses.tell(now.sink)
            draining.store(false)
            // An emit that queued its event after the last receive, while this drainer still held the claim, drained
            // nothing: look once more.
            if (held.isEmpty) return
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

        /** One whose sink is there already. */
        fun to(sink: TraceSink): LateTraceSink = LateTraceSink().also { it.bind(sink) }
    }
}
