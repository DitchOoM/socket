package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi
import java.nio.channels.SelectableChannel
import java.util.function.Supplier

/**
 * The channel a link's loop watches, read when the loop registers it: a socket reopened on another network is a new
 * channel, so the loop asks again instead of holding the first.
 */
@InternalIoApi
actual class ChannelWait(
    private val current: Supplier<out SelectableChannel>,
) {
    constructor(channel: SelectableChannel) : this(Supplier { channel })

    /** The channel to register now. */
    fun channel(): SelectableChannel = current.get()
}
