package com.ditchoom.quic.quiche

import com.ditchoom.address.SocketAddress
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.sansio.EngineApi
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel

/** What a connection or a listener of the caller's own reads and writes: a channel the caller lent, or a link the caller gave. */
@OptIn(ExperimentalDatagramApi::class, EngineApi::class)
internal sealed interface QuicOver {
    /** A datagram channel the caller bound and keeps. */
    class Channel(
        val channel: AnyPeerDatagramChannel,
    ) : QuicOver

    /**
     * A link the caller made and keeps, read and written by the loop itself with no copy between: [local] is the address QUIC names this
     * end of the link by, which need not be one any host has.
     */
    class Link(
        val link: DatagramLink,
        val local: SocketAddress,
    ) : QuicOver
}
