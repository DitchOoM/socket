@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.trace

import com.ditchoom.io.Clocks
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.trace.RecordingWrites
import com.ditchoom.trace.TraceSink
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update

/** How a capture's sinks are reached, for one who records under it: a connection, a server, a connect under way. */
internal sealed interface TraceMemory {
    /** What [sink] is called through. */
    fun sinkFor(sink: TraceSink): RecorderSink

    /** What a sink that is not there yet will be called through. */
    fun lateSink(): LateRecorderSink

    /** The same way for one more. */
    fun another(): Another

    /** What bounds the wait for a sink reads: the queue's own clocks, or [otherwise] where there is no queue. */
    fun clocksOr(otherwise: Clocks): Clocks

    /** Its holder records no datagram any more. Any number of times. */
    fun letGo()

    /** The sinks are called where events are recorded: nothing is held. */
    data object InPlace : TraceMemory {
        // One caller at a time: whoever finds another at work leaves its event to it.
        override fun sinkFor(sink: TraceSink): RecorderSink = LateTraceSink.to(sink)

        override fun lateSink(): LateRecorderSink = LateTraceSink()

        override fun another() = Another.One(this)

        override fun clocksOr(otherwise: Clocks) = otherwise

        override fun letGo() = Unit
    }

    /** One holder's part in the memory of [live]. Whoever gets another once a sink was made here records to that sink too. */
    class Part(
        private val live: LiveTraces.Live,
        sinks: List<OffLoopTraceSink> = emptyList(),
    ) : TraceMemory {
        private val let = AtomicBoolean(false)

        /** What its holder records to. The connection of each is over once all who have it let go. */
        private val sinks = AtomicReference(sinks)

        override fun sinkFor(sink: TraceSink): RecorderSink = mine(OffLoopTraceSink(sink, live.queue))

        override fun lateSink(): LateRecorderSink = mine(OffLoopTraceSink(live.queue))

        private fun mine(sink: OffLoopTraceSink) = sink.also { sinks.update { all -> all + it } }

        // In the queue the recorder writes to, never in one made since for the same writes.
        override fun another(): Another {
            val all = sinks.load()
            val held = all.takeWhile { it.hold() }
            if (held.size == all.size && live.queue.hold()) return Another.One(Part(live, all))
            held.forEach { it.letGo() }
            return Another.Over
        }

        override fun clocksOr(otherwise: Clocks) = live.clocks

        override fun letGo() {
            if (let.exchange(true)) return
            sinks.load().forEach { it.letGo() }
            live.queue.letGo()
        }
    }

    /** One more holder of the same memory. */
    sealed interface Another {
        class One(
            val memory: TraceMemory,
        ) : Another

        /** Nobody held it any more: it went back, or what records here is over. */
        data object Over : Another
    }

    /** What needed a recording's memory, or the refusal where that could not be made. */
    sealed interface Made<out T> {
        class Ok<T>(
            val value: T,
        ) : Made<T>

        class Refused(
            val refusal: QuicRefusal.CaptureMemory,
        ) : Made<Nothing>
    }

    companion object {
        /** A part in the memory [writes] asks for, which is never a connection's: it may outlive every one of them. */
        fun of(
            writes: RecordingWrites,
            clocks: Clocks,
        ): Made<TraceMemory> =
            when (writes) {
                is RecordingWrites.Through -> Made.Ok(InPlace)
                is RecordingWrites.Gathered -> LiveTraces.partIn(writes, clocks)
            }
    }
}

/** What [make] makes, which then lets go of this part itself; let go of here if [make] throws. */
internal inline fun <T> TraceMemory.backIfThrows(make: () -> T): T =
    try {
        make()
    } catch (thrown: Throwable) {
        letGo()
        throw thrown
    }
