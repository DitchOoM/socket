package com.ditchoom.quic

import com.ditchoom.outcome.End
import com.ditchoom.outcome.FailureException

/**
 * Thrown when a QUIC stream or connection operation fails because the connection (or stream) is gone.
 *
 * A final exception of its own: it no longer extends the transport's exception, because the transport's failures are one
 * sealed tree that another module cannot extend. What to do about any of them is its `failure.kind`, which every module's
 * exception answers alike. It carries the typed [end] the connection reached and the [circumstance] the local endpoint was
 * in, so a caller never parses the message.
 */
class QuicCloseException private constructor(
    /** How the connection ended, exhaustively. */
    val end: QuicConnectionEnd,
    /** What the local endpoint was doing when it ended; see [QuicCloseCircumstance]. */
    val circumstance: QuicCloseCircumstance,
    cause: Throwable?,
) : Exception(cause),
    FailureException {
    override val message: String get() = withReason(end.summaryDuring(circumstance), end)

    /** The [end] as every protocol tells one: its kind says what to do. */
    override val failure: End get() = end.asEnd()

    /** The protocol error code [end] carries, for callers that want the *why* without the *who*: see [QuicConnectionEnd.quicError]. */
    val quicError: QuicError get() = end.quicError

    /**
     * A close that names its [end]. The message is derived from [circumstance] and the end's reason; the cause, for
     * stack traces only, is the end's thrown object when it has one.
     */
    constructor(
        end: QuicConnectionEnd,
        circumstance: QuicCloseCircumstance,
    ) : this(end, circumstance, end.thrownForTrace())

    private companion object {
        /** [message] with the end appended unless it closed cleanly: "connection closed [peer: ProtocolViolation (0xa)]". */
        fun withReason(
            message: String,
            end: QuicConnectionEnd,
        ): String = if (end.closedCleanly()) message else "$message [${end.describe()}]"

        /** A side's close with no error, or a server's stop that sent its close: nothing went wrong. */
        fun QuicConnectionEnd.closedCleanly(): Boolean =
            when (this) {
                is QuicConnectionEnd.ByASide -> quicError is QuicError.NoError
                QuicConnectionEnd.Lifecycle.ServerClosed -> true
                else -> false
            }
    }
}

/** The message of a close that ended with [this] while the endpoint was in [circumstance]: a denial names its remedy. */
private fun QuicConnectionEnd.summaryDuring(circumstance: QuicCloseCircumstance): String =
    when (this) {
        is QuicConnectionEnd.Refused.AccessDenied -> "${circumstance.summary()}: ${denial.access.description}; ${denial.remedy.summary()}"
        else -> circumstance.summary()
    }

/** The thrown object [this] end carries, kept as an exception's cause for stack traces only. */
private fun QuicConnectionEnd.thrownForTrace(): Throwable? =
    when (this) {
        is QuicConnectionEnd.OurFailure.Processing -> thrown
        is QuicConnectionEnd.OurFailure.Caller -> thrown
        is QuicConnectionEnd.OurFailure.Loop -> thrown
        is QuicConnectionEnd.Network.SocketFailed ->
            when (val fault = fault) {
                is QuicSocketFault.Unnamed -> fault.thrown
                is QuicSocketFault.ReopenRefused -> fault.thrown
                is QuicSocketFault.MoveRefused -> fault.thrown
                is QuicSocketFault.OpenRefused -> fault.thrown
                is QuicSocketFault.Closed, is QuicSocketFault.DescriptorsExhausted -> null
            }
        is QuicConnectionEnd.ByASide, is QuicConnectionEnd.TimedOut, is QuicConnectionEnd.Refused, is QuicConnectionEnd.Lifecycle,
        is QuicConnectionEnd.OurFailure.LoopStopped, is QuicConnectionEnd.Network.Lost, is QuicConnectionEnd.Network.LocalAddressGone,
        is QuicConnectionEnd.Network.NoWayBack, is QuicConnectionEnd.Network.NoUsablePath, is QuicConnectionEnd.Network.NoErrorRecorded,
        -> null
    }
