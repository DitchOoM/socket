package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.quic.quiche.core.udp.Thrown

/** What [LoopSet.place] answers. */
internal sealed interface Placement {
    class Placed(
        val running: RunningLoop,
    ) : Placement

    data object SetClosed : Placement

    /** The factory makes memory a JDK socket cannot read into. */
    data object NotJdkMemory : Placement

    /** The factory refused memory the loop starts with, with what it threw; what it had given is given back. */
    class MemoryRefused(
        val thrown: Thrown,
    ) : Placement

    /** The native stack could not open the loop's poller. */
    class PollerRefused(
        val refusal: SocketRefusal,
    ) : Placement

    /** The platform refused the loop's thread, with what it threw; the set holds no loop for it. */
    class ThreadRefused(
        val thrown: Thrown,
    ) : Placement
}
