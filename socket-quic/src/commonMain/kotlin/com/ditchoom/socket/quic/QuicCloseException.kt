package com.ditchoom.socket.quic

import com.ditchoom.socket.SocketClosedException

/**
 * Thrown when a QUIC stream or connection operation fails because the connection (or stream) is gone.
 *
 * Extends [SocketClosedException] so it is caught alongside TCP/TLS connection-lost errors
 * (`catch (e: SocketClosedException)`, or `catch (e: IOException)` on JVM/Android), and carries the typed [end] the
 * connection reached and the [circumstance] the local endpoint was in, so a caller never parses the message.
 */
class QuicCloseException private constructor(
    /** How the connection ended, exhaustively. */
    val end: QuicConnectionEnd,
    /** What the local endpoint was doing when it ended; see [QuicCloseCircumstance]. */
    val circumstance: QuicCloseCircumstance,
    message: String,
    cause: Throwable?,
) : SocketClosedException(withReason(message, end.closeReason), cause) {
    /**
     * Why the connection ended — including **which side** closed it and whether the protocol explained
     * the close at all; derived from [end]. Match on it; do not infer the side from [quicError], which
     * cannot express it.
     */
    val closeReason: QuicCloseReason get() = end.closeReason

    /**
     * The protocol error code this close carries, for callers that want the *why* without the *who*. A close that names
     * no error, [QuicCloseReason.Graceful] and [QuicCloseReason.Unspecified], answers [QuicError.NoError]; match on
     * [closeReason] to tell them apart.
     */
    val quicError: QuicError get() = closeReason.errorOrNoError()

    /**
     * A close that names its [end]. The message is derived from [circumstance] and the end's reason; the cause, for
     * stack traces only, is the end's thrown object when it has one.
     */
    constructor(
        end: QuicConnectionEnd,
        circumstance: QuicCloseCircumstance,
    ) : this(end, circumstance, end.summaryDuring(circumstance), end.thrownForTrace())

    private companion object {
        /** [message] with the reason appended when it names a failure: "connection closed [peer: ProtocolViolation (0xa)]". */
        fun withReason(
            message: String,
            reason: QuicCloseReason,
        ): String =
            when {
                reason is QuicCloseReason.Graceful -> message
                reason !is QuicCloseReason.Unspecified && reason.errorOrNoError() is QuicError.NoError -> message
                else -> "$message [${reason.describe()}]"
            }
    }
}

/**
 * The [QuicError] to report for a reason that may name none — [QuicError.NoError] for
 * [QuicCloseReason.Graceful] and [QuicCloseReason.Unspecified].
 *
 * Lossy by construction, and confined to the thrown channel's [QuicCloseException.quicError] and the
 * few places that want an error code and nothing else. Anything deciding *how a connection ended*
 * should match on the reason.
 */
internal fun QuicCloseReason.errorOrNoError(): QuicError =
    when (this) {
        is QuicCloseReason.ByPeer -> error
        is QuicCloseReason.ByLocal -> error
        QuicCloseReason.Graceful, QuicCloseReason.Unspecified -> QuicError.NoError
    }

/** The message of a close that ended with [this] while the endpoint was in [circumstance]: a denial names its remedy. */
private fun QuicConnectionEnd.summaryDuring(circumstance: QuicCloseCircumstance): String =
    when (this) {
        is QuicConnectionEnd.AccessDenied -> "${circumstance.summary()}: ${denial.access.description}; ${denial.remedy.summary()}"
        else -> circumstance.summary()
    }

/** The thrown object [this] end carries, kept as an exception's cause for stack traces only. */
private fun QuicConnectionEnd.thrownForTrace(): Throwable? =
    when (this) {
        is QuicConnectionEnd.ProcessingFailed -> thrown
        is QuicConnectionEnd.CallerFailed -> thrown
        is QuicConnectionEnd.LoopFailed -> thrown
        is QuicConnectionEnd.SocketFailed ->
            when (val fault = fault) {
                is QuicSocketFault.Unnamed -> fault.thrown
                is QuicSocketFault.Repeated -> fault.thrown
                is QuicSocketFault.ReopenRefused -> fault.thrown
                is QuicSocketFault.MoveRefused -> fault.thrown
                is QuicSocketFault.OpenRefused -> fault.thrown
                is QuicSocketFault.Closed -> null
            }
        is QuicConnectionEnd.ByPeerTransport, is QuicConnectionEnd.ByPeerApplication,
        is QuicConnectionEnd.ByLocal, is QuicConnectionEnd.IdleTimeout,
        is QuicConnectionEnd.HandshakeTimedOut, is QuicConnectionEnd.HandshakeSendRefused, is QuicConnectionEnd.AccessDenied,
        is QuicConnectionEnd.NeverSent, is QuicConnectionEnd.LoopStopped,
        is QuicConnectionEnd.ServerClosed,
        is QuicConnectionEnd.ServerClosedUnsettled, is QuicConnectionEnd.NoErrorRecorded, is QuicConnectionEnd.Released,
        is QuicConnectionEnd.NetworkLost, is QuicConnectionEnd.LocalAddressGone, is QuicConnectionEnd.NoUsablePath,
        is QuicConnectionEnd.EarlyDataRejected, is QuicConnectionEnd.ServerCertificateRefused,
        -> null
    }
