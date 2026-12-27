package com.ditchoom.quic

import com.ditchoom.outcome.Value

/**
 * What a connection still holds for its application once it has closed: bytes it received on a stream,
 * or a stream's FIN or RESET, that no read has returned to its caller yet — including bytes already handed
 * to a read that has not returned.
 */
@InternalQuicApi
sealed interface QuicUnreadAtClose {
    /** The connection has not closed; what it receives is still arriving. */
    data object ConnectionOpen : QuicUnreadAtClose

    /** Closed, and every stream's received bytes and terminal FIN or RESET have been read or released. */
    data object AllRead : QuicUnreadAtClose

    /**
     * Closed, and each of [streams] still holds received bytes (queued, or handed to a read that has not
     * returned), a FIN or a RESET not yet read.
     */
    @Value
    class Unread(
        val streams: Set<QuicStreamId>,
    ) : QuicUnreadAtClose {
        /** This with [stream] read to its end: [AllRead] once no stream is left. */
        fun without(stream: QuicStreamId): QuicUnreadAtClose =
            (streams - stream).let { left -> if (left.isEmpty()) AllRead else Unread(left) }
    }
}
