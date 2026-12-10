package com.ditchoom.transport.loop

/** The platform's handle to a socket a [Poller] can watch: a channel on the JDK stack, a descriptor on the native one. */
@InternalSocketLoopApi
expect class SocketRef

/** What a native poller watches for a socket, read when the socket is added: a reopened socket has a new descriptor. */
@InternalSocketLoopApi
sealed interface PollHandle {
    class Descriptor(
        val fd: Int,
    ) : PollHandle

    /** Readiness that arrives by completion (Network.framework) or through the JDK stack's selector. */
    data object NotPolled : PollHandle
}

@InternalSocketLoopApi
expect fun SocketRef.pollHandle(): PollHandle

/** A socket no poller watches on either stack: its io wakes the loop itself when it has news. */
@InternalSocketLoopApi
expect fun notPolledRef(): SocketRef

/** How a selector's ready keys are read: the consumer form allocates nothing; the set form allocates a node per key. */
@InternalSocketLoopApi
enum class SelectedKeys { ByConsumer, BySet }

/** Counts the times a thread other than the loop ended the loop's wait. */
@InternalSocketLoopApi
fun interface WakeCounter {
    fun woke()
}
