@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.trace

import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** Accepted connections that ended before the application's trace factory was asked for them: nothing of theirs can say so, so the next trace does. */
internal class Untraced {
    private val untold = AtomicInt(0)

    fun add() {
        untold.addAndFetch(1).let { }
    }

    /** Tells [sink], whose own connection has recorded for [at], how many there were since the last trace was told, if any. */
    fun tell(
        sink: TraceSink,
        at: Duration,
    ) {
        val count = untold.exchange(0)
        if (count == 0) return
        sink.emit(
            TraceEvent.Drop(at, TYPE, "$count accepted connection(s) not traced so far: they ended before the trace factory was asked"),
        )
    }

    companion object {
        /** The [TraceEvent.Drop.type] of that word. */
        const val TYPE = "com.ditchoom.quic.quiche.trace.Untraced"
    }
}
