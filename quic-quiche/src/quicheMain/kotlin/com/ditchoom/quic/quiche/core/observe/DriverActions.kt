package com.ditchoom.quic.quiche.core.observe

import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.QuicError

/**
 * What a connection's driver hands quiche besides datagrams and timeouts, recorded into its flight ring as it happens,
 * allocating nothing: the application's stream writes, a close, an id of ours for the peer. With the datagrams, the
 * passes and the timer firings the ring holds beside them, they are the order a recording's replay drives a fresh
 * quiche through. quiche reads no clock for any of them, so each is stamped with the time of the record before it and
 * reads none either. Inside the connection only.
 */
@Confined
internal class DriverActions(
    private val ring: FlightRing,
) {
    /**
     * quiche was offered [offered] bytes of [stream] ending as the `WriteEnd` of ordinal [end], and took [taken], or
     * refused them with that code when negative.
     */
    fun streamWrite(
        stream: Long,
        offered: Int,
        taken: Int,
        end: Int,
    ) = ring.put(FlightKind.StreamWrite, newest(), end, 0, 0, 0, stream, (offered.toLong() shl HALF) or (taken.toLong() and LOW))

    /** quiche was asked to close the connection with [error]. */
    fun closeAsked(error: QuicError) {
        val space = if (error is QuicError.ApplicationError) CloseSpace.Application else CloseSpace.Transport
        ring.put(FlightKind.CloseAsked, newest(), space.ordinal, 0, 0, 0, error.code, 0L)
    }

    /** quiche took one more id of ours for the peer, as sequence number [seq], told to do as the `AtLimit` of ordinal [atLimit]. */
    fun idIssued(
        seq: Long,
        atLimit: Int,
    ) = ring.put(FlightKind.IdIssued, newest(), atLimit, 0, 0, 0, seq, 0L)

    private fun newest(): Long = if (ring.size == 0) 0L else ring.nanosAt(ring.size - 1)

    private companion object {
        const val HALF = 32
        const val LOW = 0xFFFFFFFFL
    }
}
