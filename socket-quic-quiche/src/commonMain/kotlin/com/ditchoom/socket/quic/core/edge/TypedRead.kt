package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicAppErrorCode

/** What one [TypedQuicStream.receive] came to: a value, or the end of the stream with how it ended. */
internal sealed interface TypedRead<out T> {
    /** A whole frame arrived, decoded as [value]. */
    data class Data<out T>(
        val value: T,
    ) : TypedRead<T>

    /** The stream gives no more. */
    sealed interface End : TypedRead<Nothing>

    /** The peer finished the stream and every frame it sent was read. */
    data object PeerFinished : End

    /** The peer reset the stream with [code]. */
    data class PeerReset(
        val code: QuicAppErrorCode,
    ) : End
}
