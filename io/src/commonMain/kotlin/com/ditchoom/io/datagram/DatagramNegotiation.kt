package com.ditchoom.io.datagram

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Value

/**
 * Whether the peer agreed to carry datagrams on a connection, settled by the handshake: the one answer a QUIC connection and a
 * WebTransport session give for their `datagrams`. A caller reads it with a `when`, and only a [Negotiated] answer holds a datagram
 * endpoint, so a send on a connection whose peer never agreed cannot be written, and a caller that shrinks and retries on
 * [DatagramSend.Dropped.TooBig] cannot loop against a peer that will never take a datagram.
 *
 * The answer is fixed for the life of the value: a connection hands its value out once the handshake settled it (see each
 * transport's `datagrams` for when that is, 0-RTT included), so there is no "not known yet" case. The name is the question, as
 * [DatagramDelivery] and [DatagramSend] are; the cases are the two answers, as the same two words are in QUIC's feature table.
 */
@ExperimentalIoApi
sealed interface DatagramNegotiation {
    /** Both ends agreed to carry datagrams: [datagrams] is the connection's endpoint, with every send and receive. */
    @Value
    class Negotiated(
        val datagrams: Datagrams.OnePeer,
    ) : DatagramNegotiation {
        override fun toString(): String = "Negotiated($datagrams)"
    }

    /** The peer, or this end, did not agree to carry datagrams: the connection has no datagram endpoint, and none will appear. */
    data object NotNegotiated : DatagramNegotiation
}
