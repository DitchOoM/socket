package com.ditchoom.quic.quiche.link

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.quic.quiche.core.udp.BatchLimits

/**
 * What an endpoint's links throw when their own invariants break. Each is a named type carrying the values that broke it: a caller or a
 * test reads the fields, not a message. They are programming errors (the loop's single-reader discipline, a batch's size), never a
 * network outcome, which is a typed result.
 */
internal sealed class LinkBreach(
    message: String = "",
) : IllegalStateException(message)

/** A read was begun into a batch still holding [held] datagrams of the read before; the next read would overwrite them. */
internal class BatchNotEmpty(
    val held: Int,
) : LinkBreach()

/** A batch of [slots] slots of [slotBytes] bytes each cannot be laid in [capacity] bytes (or has no slot). */
internal class BatchDoesNotFit(
    val slots: Int,
    val slotBytes: Int,
    val capacity: Int,
) : LinkBreach()

/** What the socket of ticket [ticket] waits on was asked for, and no open socket here goes by it. */
internal class LinkNotHeld(
    val ticket: Int,
) : LinkBreach()

/** The link refused with a [refusal] that QUIC has no name of its own for. */
internal class LinkRefused(
    val refusal: DatagramRefusal,
) : LinkBreach(refusal.toString())

/** Slots of these limits lie in a block of [capacity] bytes. */
internal fun BatchLimits.mustFit(capacity: Int) {
    if (maxDatagrams < 1 || maxDatagramSize < 1 || maxDatagrams.toLong() * maxDatagramSize > capacity) {
        throw BatchDoesNotFit(maxDatagrams, maxDatagramSize, capacity)
    }
}

/** The [held] datagrams of the last read are read: there are none. */
internal fun mustBeRead(held: Int) {
    if (held != 0) throw BatchNotEmpty(held)
}
