package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.socket.quic.QuicConnectionEnd

/** What one datagram receive of the core came to, grouped as a send's is. */
internal sealed interface SingleDatagramReceive {
    /** A datagram arrived in [buffer], which is the caller's from here on. */
    class Received(
        val buffer: PlatformBuffer,
    ) : SingleDatagramReceive

    /** No datagram was received. */
    sealed interface NotReceived : SingleDatagramReceive {
        /** Another receive of this connection is under way: its datagrams have one receiver at a time. */
        data object ReceiverBusy : NotReceived

        /** No datagram will arrive: stop receiving. */
        sealed interface Unavailable : NotReceived {
            data object NotNegotiated : Unavailable

            /** The connection ended with [end]. */
            class ConnectionEnded(
                val end: QuicConnectionEnd,
            ) : Unavailable
        }
    }
}
