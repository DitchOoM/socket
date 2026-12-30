package com.ditchoom.tcp

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureException
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.transport.InternalSocketApi

/**
 * What only TCP can say went wrong. Everything a socket shares with the other transports (reset, timeout, refused, TLS,
 * descriptors) is `TransportFailure` in the root module; this tree holds TCP's own cases, each with its kind.
 *
 * ```text
 * TcpFailure
 * └── ListenerNotBound
 * ```
 *
 * A throw carries one in the final [TcpException]; `failureFacts()` answers for it like for any module's exception.
 *
 * Not for an app: the one case is made by the listener seam ([PlatformTcpListener], itself `@InternalSocketApi`), whose `port()` an app never calls (it
 * asks the [TcpListener] it bound with `bindTcp`). The TCP errors an app sees are `TransportFailure`, in a result or in a `TransportException`.
 */
@InternalSocketApi
@OptIn(ProtocolAuthor::class)
public sealed interface TcpFailure : Failure {
    /** What this says, for the exception's message. */
    public val description: String

    /**
     * [PlatformTcpListener.port] was asked of a listener no `bind` has completed on. The caller's order of calls is wrong, so
     * it is never retried as it stands; nothing was sent.
     */
    public data object ListenerNotBound : TcpFailure {
        override val description: String get() = "the listener is not bound"
        override val kind: FailureKind get() = FailureKind.wrongCall
    }
}

/** The one exception TCP throws for its own cases: match [failure] for the leaf, or ask `failureFacts()` for the facts. Not for an app: see [TcpFailure]. */
@InternalSocketApi
public class TcpException(
    override val failure: TcpFailure,
) : Exception(),
    FailureException {
    override val message: String get() = failure.description
}
