package com.ditchoom.socket.quic

import com.ditchoom.buffer.ReadBuffer

/**
 * Outcome of [QuicScope.receiveDatagram]: a datagram, or the connection's close reason. A `when` over it
 * handles both, with no sentinel to misread.
 */
sealed interface DatagramReceiveResult {
    /**
     * A datagram arrived. Ownership of [buffer] transfers to the caller, who must release it
     * (`freeNativeMemory()`); for a pooled [com.ditchoom.buffer.BufferFactory] that returns it to the pool.
     */
    data class Received(
        val buffer: ReadBuffer,
    ) : DatagramReceiveResult

    /** The connection is gone; no further datagrams will arrive. [error] is the structured close reason. */
    data class ConnectionClosed(
        val error: QuicError,
    ) : DatagramReceiveResult
}
