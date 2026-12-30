package com.ditchoom.quic

import com.ditchoom.io.datagram.DatagramRefusal

/** What an engine throws for a socket it could not open, when it knows why: a port in use then reads as it does over TCP and UDP. */
@InternalQuicApi
interface SocketOpenRefused {
    val why: DatagramRefusal
}
