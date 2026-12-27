package com.ditchoom.io.datagram

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Value

/** The kernel buffers a socket was given: the system may round or cap what [SocketBufferSizes] asked for. */
@InternalIoApi
sealed interface GrantedSocketBuffers {
    /** The platform does not say what it gave. */
    data object NotReported : GrantedSocketBuffers

    /** The socket holds [send] bytes for sending and [receive] for receiving. */
    @Value
    class Granted
        @InternalIoApi
        constructor(
            val send: ByteCount,
            val receive: ByteCount,
        ) : GrantedSocketBuffers
}
