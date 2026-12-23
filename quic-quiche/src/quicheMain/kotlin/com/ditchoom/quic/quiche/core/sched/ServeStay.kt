package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.loop.Nanos

/**
 * Whether whoever is inside a connection, and finds more to serve once it served it, serves it once more. Every serve that repeats
 * until nothing is left asks this: a peer, or other threads, that answer faster than one serve takes bring work for as long as they go
 * on, and hold the thread with them.
 */
internal enum class ServeStay {
    /** It serves once more: what came is little. */
    Stays,

    /**
     * What came waits for the loop's next pass. A caller's thread is the application's, or a handler pool's with other handlers
     * behind this one; the loop's has other connections.
     */
    Leaves,
    ;

    companion object {
        /**
         * After [served] serves that found more, at [now], the first of them at [began]. Bounded as the other turns of a thread are:
         * by a lane's turn ([HandlerPool.TURN_BUDGET]) and by a long step ([StreamSteer.LONG_STEP_NANOS]).
         */
        fun after(
            served: Int,
            began: Nanos,
            now: Nanos,
        ): ServeStay = if (served >= HandlerPool.TURN_BUDGET || now.value - began.value >= StreamSteer.LONG_STEP_NANOS) Leaves else Stays
    }
}
