package com.ditchoom.sansio

import com.ditchoom.outcome.Failure
import kotlin.jvm.JvmInline
import kotlin.time.Duration

/**
 * Where a session is in its life. Final: these six cases for good; new information arrives as a property on a case
 * (a new constructor beside the old), never as a new case. A pure value: `sans-io-call` holds it in a `StateFlow`.
 */
@ExperimentalSansIoApi
public sealed interface SessionState {
    /** Not yet running. */
    public object Idle : SessionState {
        override fun toString(): String = "SessionState.Idle"
    }

    /** Dialling link number [attempt] (1 for the first). */
    public class Connecting(
        public val attempt: Int,
    ) : SessionState {
        override fun toString(): String = "SessionState.Connecting($attempt)"
    }

    /** A link reached the protocol machine, on [rung]. */
    public class Live(
        public val rung: RungName,
    ) : SessionState {
        override fun toString(): String = "SessionState.Live(${rung.text})"
    }

    /** The link ended with [last]; the next dial is [retryIn] after this state was reported. */
    public class Waiting(
        public val retryIn: Duration,
        public val last: Failure,
    ) : SessionState {
        override fun toString(): String = "SessionState.Waiting($retryIn, $last)"
    }

    /** An orderly close is under way; the link is aborted if it is still up [within] after it began. */
    public class Closing(
        public val within: Duration,
    ) : SessionState {
        override fun toString(): String = "SessionState.Closing($within)"
    }

    /** Over for good: closed by us, or the reconnect plan gave up after [last]. */
    public class Closed(
        public val last: Failure,
    ) : SessionState {
        override fun toString(): String = "SessionState.Closed($last)"
    }
}

/** Sees every [SessionState] change of one session, in order, on its lane. Lane code: must not block. */
@ExperimentalSansIoApi
public fun interface SessionWatch {
    public fun changed(state: SessionState)

    public companion object {
        /** Sees nothing. */
        public val None: SessionWatch = SessionWatch { }
    }
}

/** The name of one rung of a chain of transports, set by the transport in its [LinkInfo]. */
@ExperimentalSansIoApi
@JvmInline
public value class RungName(
    public val text: String,
) {
    public companion object {
        /** A transport that is the only way to its peer. */
        public val Single: RungName = RungName("single")
    }
}
