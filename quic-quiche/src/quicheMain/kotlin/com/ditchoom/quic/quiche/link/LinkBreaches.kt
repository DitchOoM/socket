package com.ditchoom.quic.quiche.link

import com.ditchoom.io.datagram.DatagramRefusal

/**
 * What the link io throws when its own invariants break. Each is a named type carrying the values that broke it: a caller or a test
 * reads the fields, not a message. They are programming errors (the loop's single-reader discipline, the slab's sizing), never a
 * network outcome; a network outcome is a typed result ([ReceiveBatchResult], [SendBatchResult], [SlabMade]).
 */
internal sealed class LinkBreach(
    message: String = "",
) : IllegalStateException(message)

/** A read was begun into a batch still holding [held] datagrams of the read before; the next read would overwrite them. */
internal class BatchNotEmpty(
    val held: Int,
) : LinkBreach()

/** A slab of [slots] slots of [slotBytes] bytes each cannot be carved from [capacity] bytes (or has no slot). */
internal class SlabDoesNotFit(
    val slots: Int,
    val slotBytes: Int,
    val capacity: Int,
) : LinkBreach()

/** The link refused with a [refusal] that has no named [com.ditchoom.quic.quiche.core.udp.UdpError] of its own. */
internal class LinkRefused(
    val refusal: DatagramRefusal,
) : LinkBreach(refusal.toString())

/** The loop that owned the receive slab stopped before a socket asked for it. */
internal class SlabSourceStopped : LinkBreach()
