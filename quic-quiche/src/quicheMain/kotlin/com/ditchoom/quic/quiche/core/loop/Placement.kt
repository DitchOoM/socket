package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.quic.quiche.core.udp.Thrown

/** What [LoopSet.place] answers. */
internal sealed interface Placement<out I : LoopIdle> {
    class Placed<out I : LoopIdle>(
        val running: RunningLoop<I>,
    ) : Placement<I>

    data object SetClosed : Placement<Nothing>

    /** The factory makes memory a JDK socket cannot read into. */
    data object NotJdkMemory : Placement<Nothing>

    /** The native stack could not open the loop's poller. */
    class PollerRefused(
        val refusal: SocketRefusal,
    ) : Placement<Nothing>

    /** The platform refused the loop's thread, with what it threw; the set holds no loop for it. */
    class ThreadRefused(
        val thrown: Thrown,
    ) : Placement<Nothing>
}
