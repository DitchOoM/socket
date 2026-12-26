package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

/** The platform's handle to a socket a [Poller] can watch: a channel on the JDK stack, a descriptor on the native one. */
@InternalIoApi
expect class SocketRef

/** What a native poller watches for a socket, read when the socket is added: a reopened socket has a new descriptor. */
@InternalIoApi
sealed interface PollHandle {
    class Descriptor(
        val fd: Int,
        val reports: Reports = Reports.WhileReady,
    ) : PollHandle

    /** Readiness that arrives by completion (Network.framework) or through the JDK stack's selector. */
    data object NotPolled : PollHandle
}

/** When a seated socket is reported ready. */
@InternalIoApi
enum class Reports {
    /** At every wait of the poller, for as long as it is ready: whoever is told and does not take it asks for less, or the poller never waits. */
    WhileReady,

    /**
     * Once when something arrives, and once when interest in it begins. Interest may stay while nobody takes what is there; so a wait may
     * begin only after a call that found nothing.
     */
    OnArrival,
}

@InternalIoApi
expect fun SocketRef.pollHandle(): PollHandle

/** A socket no poller watches on either stack: its io wakes the loop itself when it has news. */
@InternalIoApi
expect fun notPolledRef(): SocketRef

/** How a selector's ready keys are read: the consumer form allocates nothing; the set form allocates a node per key. */
@InternalIoApi
enum class SelectedKeys { ByConsumer, BySet }

/** Counts the times a thread other than the loop ended the loop's wait. */
@InternalIoApi
fun interface WakeCounter {
    fun woke()
}
