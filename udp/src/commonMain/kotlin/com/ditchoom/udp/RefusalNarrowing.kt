package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal

// An engine's error mapper answers in the whole vocabulary: one code, one leaf. The place that uses the answer knows which family it
// can carry (a pass, a close, an open), and these three say what the leaves of the other families mean there. A leaf the place cannot
// carry is reported as the platform's own unnamed error, so nothing is guessed.

/** This answer as the refusal of a whole pass: an address that is gone under a socket is the network gone; a leaf that is about one peer or only about open has no meaning for a pass. */
@OptIn(InternalIoApi::class)
internal fun DatagramRefusal.forPass(): DatagramRefusal.PassRefusal =
    when (this) {
        is DatagramRefusal.PassRefusal -> this
        is DatagramRefusal.Address -> DatagramRefusal.LinkRefusal.NetworkGone
        else -> DatagramRefusal.LinkRefusal.Broken.Os(-1)
    }

/**
 * This answer to one record's send on a link of any peer. The target is the datagram's, so what the system says
 * about it is that record's refusal: no route, no address, an argument the system does not take, an error no leaf names. The link goes on. A shortage of memory passes, as a full queue does. What is left ends the link:
 * the socket is closed, or the platform has no such call. A socket that is broken in any other way says so to its next read.
 */
@OptIn(InternalIoApi::class)
internal fun DatagramRefusal.forRecordOfAnyPeer(): DatagramRefusal =
    when (this) {
        is DatagramRefusal.PeerRefusal, is DatagramRefusal.NotNow -> this
        DatagramRefusal.LinkRefusal.Closed, DatagramRefusal.LinkRefusal.Broken.Unsupported -> this
        DatagramRefusal.LinkRefusal.Broken.OutOfMemory -> DatagramRefusal.NotNow.NoBuffers
        else -> DatagramRefusal.PeerRefusal.Unreachable.Host
    }

/** This answer as the refusal of a close: only a socket's own refusals make sense. */
@OptIn(InternalIoApi::class)
internal fun DatagramRefusal.forClose(): DatagramRefusal.LinkRefusal =
    when (this) {
        is DatagramRefusal.LinkRefusal -> this
        else -> DatagramRefusal.LinkRefusal.Broken.Os(-1)
    }

/** This answer as the refusal of an open (or of a re-open): a leaf that only a running socket can say is the platform's own unnamed error. */
@OptIn(InternalIoApi::class)
internal fun DatagramRefusal.forOpen(): DatagramRefusal.OpenRefusal =
    when (this) {
        is DatagramRefusal.OpenRefusal -> this
        // While a socket is opened there is no peer to refuse: what is not permitted is the bind.
        DatagramRefusal.PeerRefusal.NotPermitted -> DatagramRefusal.Address.NotPermitted
        else -> DatagramRefusal.LinkRefusal.Broken.Os(-1)
    }
