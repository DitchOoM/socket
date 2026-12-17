package com.ditchoom.io.datagram

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.InternalIoApi

/** The kernel buffers a socket was given: the system may round or cap what [SocketBufferSizes] asked for. */
@InternalIoApi
sealed interface GrantedSocketBuffers {
    /** The platform does not say what it gave. */
    data object NotReported : GrantedSocketBuffers

    /** The socket holds [send] bytes for sending and [receive] for receiving. */
    data class Granted(
        val send: ByteCount,
        val receive: ByteCount,
    ) : GrantedSocketBuffers
}
