package com.ditchoom.socket.quic

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * libquiche's virtual clock on the calling thread, for a simulation: until [clearThreadVirtualTime], every clock read
 * libquiche makes on this thread returns `nanos` from the library's fixed per-process anchor, so loss detection, PTO,
 * RTT sampling, pacing and congestion run on the caller's time. The value is thread-local: quiche is single-threaded
 * per connection, and [CallerClockQuicheApi] sets it in the same synchronous frame as each connection call.
 */
internal interface QuicheVirtualClock {
    fun setThreadVirtualTimeNanos(nanos: Long)

    fun clearThreadVirtualTime()
}

/**
 * The virtual clock of the backend this process loaded. A process loads one libquiche, so its thread clock is the
 * same whichever api object, or decorator of one, makes the call. Before a backend has loaded there is no libquiche
 * clock to pin: a simulation over a test double models time in Kotlin, and its pins do nothing.
 */
@OptIn(ExperimentalAtomicApi::class)
internal object QuicheVirtualClocks {
    private object NoLibrary : QuicheVirtualClock {
        override fun setThreadVirtualTimeNanos(nanos: Long) = Unit

        override fun clearThreadVirtualTime() = Unit
    }

    private val loaded = AtomicReference<QuicheVirtualClock>(NoLibrary)

    /** A real backend names its clock when it loads. */
    fun loaded(clock: QuicheVirtualClock) = loaded.store(clock)

    fun current(): QuicheVirtualClock = loaded.load()
}

/** Pins libquiche's clock on the calling thread to [nanos]; see [QuicheVirtualClock]. */
@Suppress("UnusedReceiverParameter") // holding an api is what says a backend may be loaded
internal fun QuicheApi.setThreadVirtualTimeNanos(nanos: Long) = QuicheVirtualClocks.current().setThreadVirtualTimeNanos(nanos)

/** Releases the calling thread's pin, so a pooled thread never carries virtual time into later work. */
@Suppress("UnusedReceiverParameter")
internal fun QuicheApi.clearThreadVirtualTime() = QuicheVirtualClocks.current().clearThreadVirtualTime()
