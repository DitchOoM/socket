package com.ditchoom.quic

import com.ditchoom.outcome.Delivery
import com.ditchoom.outcome.FailureException
import com.ditchoom.outcome.FailureFacts

/**
 * Thrown when a QUIC stream or connection operation fails because the connection (or stream) is gone.
 *
 * A final exception of its own: it no longer extends the transport's exception, because the transport's failures are one
 * sealed tree that another module cannot extend. A uniform "any connection lost" check asks the facts
 * (`failureFacts()`: `state` is `Ended`), which every module's exception answers alike. It carries the typed [end] the
 * connection reached and the [circumstance] the local endpoint was in, so a caller never parses the message.
 *
 * Interim (alpha10, first slice of the failure tree): the exception answers [QuicEndFacts], facts derived from the group of
 * its [end]. The QUIC failure tree replaces this with `QuicException(failure)` in a later slice.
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

    override val failure: FailureFacts get() = QuicEndFacts(end)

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

/** The interim facts of a QUIC close, derived from the group of its [end]. */
internal data class QuicEndFacts(
    val end: QuicConnectionEnd,
) : FailureFacts {
    override val state: FailureFacts.State
        get() =
            when (end) {
                is QuicConnectionEnd.Refused.ClientCertificate -> FailureFacts.State.Ended(Delivery.Undelivered.SentNoAck)
                is QuicConnectionEnd.Refused -> FailureFacts.State.NeverOpened
                is QuicConnectionEnd.Lifecycle.NeverSent -> FailureFacts.State.Ended(Delivery.Undelivered.NotSent)
                else -> FailureFacts.State.Ended(Delivery.Undelivered.SentNoAck)
            }

    override val cause: FailureFacts.Cause
        get() =
            when (end) {
                is QuicConnectionEnd.ByASide.ByLocal -> FailureFacts.Cause.Local
                is QuicConnectionEnd.ByASide -> FailureFacts.Cause.Peer
                is QuicConnectionEnd.TimedOut -> FailureFacts.Cause.Time
                is QuicConnectionEnd.Network -> FailureFacts.Cause.Network
                is QuicConnectionEnd.Refused.ServerCertificate -> FailureFacts.Cause.Trust
                is QuicConnectionEnd.Refused.AccessDenied -> FailureFacts.Cause.Local
                is QuicConnectionEnd.Refused.ClientCertificate -> FailureFacts.Cause.Peer
                is QuicConnectionEnd.Refused.EarlyData -> FailureFacts.Cause.Peer
                is QuicConnectionEnd.Refused.HandshakeSend -> FailureFacts.Cause.Network
                is QuicConnectionEnd.OurFailure.LoopStopped -> FailureFacts.Cause.Local
                is QuicConnectionEnd.OurFailure -> FailureFacts.Cause.Defect
                is QuicConnectionEnd.Lifecycle.NeverSent -> FailureFacts.Cause.Time
                is QuicConnectionEnd.Lifecycle.Released -> FailureFacts.Cause.Caller
                is QuicConnectionEnd.Lifecycle.ServerClosed,
                is QuicConnectionEnd.Lifecycle.ServerClosedUnsettled,
                -> FailureFacts.Cause.Local
            }

    override val retry: FailureFacts.Retry
        get() =
            when (end) {
                is QuicConnectionEnd.TimedOut -> FailureFacts.Retry.Transient
                is QuicConnectionEnd.Network -> FailureFacts.Retry.OnNetworkChange
                is QuicConnectionEnd.Lifecycle.NeverSent -> FailureFacts.Retry.Transient
                else -> FailureFacts.Retry.NotAsIs
            }
}
