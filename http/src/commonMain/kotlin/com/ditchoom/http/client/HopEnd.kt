package com.ditchoom.http.client

import com.ditchoom.outcome.Failure

/** What came of the last attempt of a call: the one place that says whether a server may have acted on it. */
internal sealed interface HopEnd {
    /** Whether the server may have acted on the request. */
    val mayHaveActed: Boolean

    /** No attempt has ended yet. */
    object NotMade : HopEnd {
        override val mayHaveActed: Boolean get() = false
    }

    /** There was no connection for it, for [why]. */
    class NoConnection(
        val why: Failure,
    ) : HopEnd {
        override val mayHaveActed: Boolean get() = false
    }

    /** It had a connection, and the server certainly did not act on it. */
    object NotProcessed : HopEnd {
        override val mayHaveActed: Boolean get() = false
    }

    /** It ended before a final head came. */
    object Unanswered : HopEnd {
        override val mayHaveActed: Boolean get() = true
    }

    /** Its caller left it: cancelled, or an interceptor's limit. */
    object Left : HopEnd {
        override val mayHaveActed: Boolean get() = true
    }

    /** A final head came, and its content was cut. */
    object Cut : HopEnd {
        override val mayHaveActed: Boolean get() = true
    }

    /** The answer is whole. */
    object Answered : HopEnd {
        override val mayHaveActed: Boolean get() = true
    }

    /** A 2xx whose content goes to its reader as it comes: how it ends, that reader sees. */
    object Begun : HopEnd {
        override val mayHaveActed: Boolean get() = true
    }

    companion object {
        /** What [r]'s attempt came to, read once its caller was resumed. */
        fun of(r: Reception): HopEnd =
            when {
                r.begun !== Delivery.Decoded -> Begun
                r.outcome == Reception.O_NOT_PROCESSED -> NotProcessed
                r.status == 0 -> Unanswered
                r.outcome == Reception.O_ANSWERED -> Answered
                else -> Cut
            }
    }
}

/** What asking for a connection came to. */
internal sealed interface Acquired {
    /** The call has it. */
    object Got : Acquired

    /** Not without waiting. */
    object MustWait : Acquired

    /** The pool's limit was reached for as long as a call may wait. */
    object Busy : Acquired

    /** The client is over. */
    object Closed : Acquired

    /** None could be made, for [why]. */
    class Refused(
        val why: Failure,
    ) : Acquired

    /** The origin's shared connection is not to be had, and the call takes one over TCP, or one of its own. */
    object Elsewhere : Acquired

    companion object {
        /** The [Pool]'s answer. */
        fun of(answer: Int): Acquired =
            when (answer) {
                Pool.GOT -> Got
                Pool.WAIT -> MustWait
                Pool.BUSY -> Busy
                else -> Closed
            }
    }
}
