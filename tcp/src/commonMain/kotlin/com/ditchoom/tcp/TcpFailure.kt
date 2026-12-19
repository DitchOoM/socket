package com.ditchoom.tcp

import com.ditchoom.outcome.DeliveryAtFailure
import com.ditchoom.outcome.FailureException
import com.ditchoom.outcome.FailureFacts

/**
 * What only TCP can say went wrong. Everything a socket shares with the other transports (reset, timeout, refused, TLS,
 * descriptors) is `TransportFailure` in the root module; this tree holds TCP's own cases, each with all three facts set.
 *
 * ```
 * TcpFailure
 * └── ListenerNotBound
 * ```
 *
 * A throw carries one in the final [TcpException]; `failureFacts()` answers for it like for any module's exception.
 */
public sealed interface TcpFailure : FailureFacts {
    /** What this says, for the exception's message. */
    public val description: String

    /**
     * [PlatformTcpListener.port] was asked of a listener no `bind` has completed on. The caller's order of calls is wrong, so
     * it is never retried as it stands; nothing was sent.
     */
    public data object ListenerNotBound : TcpFailure {
        override val description: String get() = "the listener is not bound"
        override val state: FailureFacts.State get() = FailureFacts.State.StillUsable(DeliveryAtFailure.NotSent)
        override val cause: FailureFacts.Cause get() = FailureFacts.Cause.Caller
        override val retry: FailureFacts.Retry get() = FailureFacts.Retry.NotAsIs
    }
}

/** The one exception TCP throws for its own cases: match [failure] for the leaf, or ask `failureFacts()` for the facts. */
public class TcpException(
    override val failure: TcpFailure,
) : Exception(),
    FailureException {
    override val message: String get() = failure.description
}
