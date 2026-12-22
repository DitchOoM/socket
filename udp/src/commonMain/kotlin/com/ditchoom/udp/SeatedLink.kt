@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi

/**
 * A link whose socket a loop's poller watches, as the loop knows it: the loop is one of the link's parties while it watches, so a close from
 * outside the loop leaves the socket open until the loop has let go of it, and the poller never holds a descriptor number that is another
 * socket's by then.
 */
internal interface SeatedLink {
    /** The loop watches this link's socket for [seat] from now on, until [unseated]. */
    fun seated(seat: LinkSeat): Seating

    /** The loop thread: the socket is out of the poller. The last one out of a closed link releases it. */
    fun unseated()
}

/** What [SeatedLink.seated] came to. */
internal enum class Seating {
    Taken,

    /** The link is closed: there is nothing to watch, and no [SeatedLink.unseated] is owed. */
    LinkClosed,
}

/** What a watched link tells its loop. */
internal interface LinkSeat {
    /** Any thread, at least once: the link was closed, and the loop did not ask for it. */
    fun linkClosed()

    /** The loop thread, inside a re-open: the socket is about to be closed for a new one, which [socketCame] announces. */
    fun socketLeaves()

    fun socketCame()

    /** No loop watches the link. */
    object Nobody : LinkSeat {
        override fun linkClosed() = Unit

        override fun socketLeaves() = Unit

        override fun socketCame() = Unit
    }
}
