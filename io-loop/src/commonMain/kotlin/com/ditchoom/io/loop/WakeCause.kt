package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

/** Why a [Poller.await] returned. */
@InternalIoApi
enum class WakeCause { Readable, Writable, Woken, Deadline }

/** Whether the loop waits for a socket to take more output: only while the network refused a send. */
@InternalIoApi
enum class WriteInterest {
    None,
    Wanted,

    /**
     * As [Wanted], and the socket's owner reads nothing until there is room: datagrams that wait there are not reported, or the poller would end every
     * wait at once for as long as the socket takes nothing. Either of the others brings the reports back, of what came meanwhile too.
     */
    Alone,
}
