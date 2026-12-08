package com.ditchoom.socket.quic.core.observe

/** Why a loop stopped. */
internal sealed interface LoopEnd {
    /** Its owner closed it: its set, its server, or the setup that built it. */
    data object Closed : LoopEnd

    /** It failed, with [failure]. */
    sealed interface Failed : LoopEnd

    /** A pass threw [failure], past every per-connection and per-socket containment; every connection on it ended with it. */
    class PassFailed(
        val failure: Throwable,
    ) : Failed

    /** The platform refused its thread with [failure]: it never ran a pass. */
    class ThreadRefused(
        val failure: Throwable,
    ) : Failed
}

/** What the loop failed with. */
internal val LoopEnd.Failed.failure: Throwable
    get() =
        when (this) {
            is LoopEnd.PassFailed -> failure
            is LoopEnd.ThreadRefused -> failure
        }
