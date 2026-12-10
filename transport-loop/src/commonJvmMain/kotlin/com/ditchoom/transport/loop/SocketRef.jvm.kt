package com.ditchoom.transport.loop

import java.nio.channels.SelectableChannel
import java.util.function.IntSupplier
import java.util.function.Supplier

/**
 * A socket as its stack's poller watches it, read when the poller registers it: a socket reopened on a new network is
 * a new channel, or a new descriptor.
 */
@InternalSocketLoopApi
actual class SocketRef private constructor(
    val handle: SocketHandle,
) {
    constructor(current: Supplier<out SelectableChannel>) : this(SocketHandle.Channel(current))

    constructor(channel: SelectableChannel) : this(Supplier { channel })

    constructor(descriptor: IntSupplier) : this(SocketHandle.Descriptor(descriptor))

    companion object {
        val NotPolled = SocketRef(SocketHandle.NotPolled)
    }
}

/** The JDK stack watches a channel, the native stack a descriptor; each stack builds only its own. */
@InternalSocketLoopApi
sealed interface SocketHandle {
    class Channel(
        val current: Supplier<out SelectableChannel>,
    ) : SocketHandle

    class Descriptor(
        val current: IntSupplier,
    ) : SocketHandle

    /** A socket neither stack's poller watches: one lent by the caller, whose io wakes the loop itself. */
    data object NotPolled : SocketHandle
}

@InternalSocketLoopApi
actual fun SocketRef.pollHandle(): PollHandle =
    when (val socket = handle) {
        is SocketHandle.Descriptor -> PollHandle.Descriptor(socket.current.asInt)
        is SocketHandle.Channel, is SocketHandle.NotPolled -> PollHandle.NotPolled
    }

@InternalSocketLoopApi
actual fun notPolledRef(): SocketRef = SocketRef.NotPolled
