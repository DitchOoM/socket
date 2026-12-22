package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal

/**
 * This answer to one record's send on a link of any peer. The target is the datagram's, so what the system says about it is that record's
 * refusal: no route, no address, an argument the system does not take, an error no leaf names. The link goes on. A shortage of memory
 * passes, as a full queue does. What is left ends the link: the socket is closed, or the platform has no such call. A socket that is
 * broken in any other way says so to its next read.
 */
@OptIn(InternalIoApi::class)
internal fun DatagramRefusal.forRecordOfAnyPeer(): DatagramRefusal =
    when (this) {
        is DatagramRefusal.PerPeer, DatagramRefusal.WouldBlock, DatagramRefusal.NoBuffers -> this
        DatagramRefusal.Closed, DatagramRefusal.Unsupported -> this
        DatagramRefusal.OutOfMemory -> DatagramRefusal.NoBuffers
        else -> DatagramRefusal.NoRoute.Host
    }
