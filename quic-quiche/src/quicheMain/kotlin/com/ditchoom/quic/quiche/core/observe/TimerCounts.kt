package com.ditchoom.quic.quiche.core.observe

import com.ditchoom.io.loop.Confined

/** What a connection's timer did, counted by whoever is inside the connection; a test reads it between operations. */
@Confined
internal class TimerCounts {
    /** Serves that ended with the connection open: each may re-arm the timer once. */
    var serves = 0L
        private set

    /** Turns that asked the timer to re-arm. */
    var rearms = 0L
        private set

    /** Re-arms that moved the loop's deadline: each is one arming of the connection's deadline on its loop. */
    var moves = 0L
        private set

    /** Re-arms whose earliest wake was already due: the connection is served again at once, and each is a pass that may have nothing to do. */
    var arrearsRearms = 0L
        private set

    fun overdue() {
        arrearsRearms++
    }

    fun served() {
        serves++
    }

    fun rearmed() {
        rearms++
    }

    fun moved() {
        moves++
    }
}
