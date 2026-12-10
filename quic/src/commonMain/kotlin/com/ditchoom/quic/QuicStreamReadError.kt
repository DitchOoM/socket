package com.ditchoom.quic

/**
 * Why a stream read could not complete, when the peer did **not** abort the stream.
 *
 * Deliberately separate from [QuicStreamAbort], which models the peer deciding something —
 * STOP_SENDING or RESET_STREAM — and therefore requires a peer [QuicAppErrorCode]. The errors here
 * have no such code, because no peer sent one: they are the local engine reporting that it cannot
 * answer the read. Folding them into [QuicStreamAbort.Unspecified] with a fabricated `0` would make
 * the value lie about where the number came from, the same flattening `DatagramSendError` refuses:
 *
 * > Numeric codes are kept in their own namespaces on purpose … flattening them into one field would
 * > make the value lie about what it means.
 *
 * ## Why this exists at all
 * Mapping every quiche stream error onto `End.PeerFinished` would make an error indistinguishable from
 * the peer finishing politely. `End.PeerFinished` is a contract: *stop reading, release the stream, move on*. It is the
 * wrong response to a failure: a log of it cannot say whether the peer genuinely closed the stream or quiche is erroring
 * on every read, and those have opposite fixes. So these errors are thrown, as the write path throws
 * ([QuicStreamException]), and only the peer's own end is an `Outcome` failure.
 */
sealed interface QuicStreamReadError {
    /**
     * `QUICHE_ERR_INVALID_STREAM_STATE` (-7): the stream is not in a state quiche can read from.
     *
     * One of only two `stream_recv` codes reachable on a live connection — the other, STREAM_RESET,
     * is a peer abort and surfaces as [End.PeerReset][com.ditchoom.outcome.End.PeerReset]
     * instead.
     */
    data object InvalidStreamState : QuicStreamReadError

    /** A read came while another read of the same stream was still out, its block included: a stream has one reader at a time. */
    data object ReadInProgress : QuicStreamReadError

    /**
     * Any other quiche stream-recv code, kept raw in quiche's own namespace rather than renamed.
     *
     * Unreachable on a live connection as far as quiche documents, which is exactly why it is not
     * silently mapped onto one of the named cases: an unexpected code should arrive intact and
     * obviously unexpected, not disguised as something understood.
     */
    data class Quiche(
        val code: Int,
    ) : QuicStreamReadError
}

/**
 * Thrown when a QUIC stream read fails for a reason the peer did not choose — see [QuicStreamReadError].
 *
 * Like [QuicStreamException], this is deliberately **not** a [QuicCloseException]: the failure is
 * scoped to one stream and says nothing about the connection, which keeps carrying every other stream.
 * Unlike [QuicStreamException], it does not carry a peer application error code, because there is none.
 *
 * Bytes the transport already delivered still outrank it: a read drains anything quiche already handed
 * over before raising this, so buffered data is never lost to a failure that arrives behind it.
 */
class QuicStreamReadException(
    val streamId: Long,
    val error: QuicStreamReadError,
    message: String,
) : Exception(message) {
    /** A read failure described only by its type; the message is derived from [streamId] and [error]. */
    constructor(streamId: Long, error: QuicStreamReadError) : this(streamId, error, "QUIC stream $streamId read failed: $error")
}
