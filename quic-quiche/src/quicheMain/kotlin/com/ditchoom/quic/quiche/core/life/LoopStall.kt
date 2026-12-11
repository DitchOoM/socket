package com.ditchoom.quic.quiche.core.life

import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LocalStall
import com.ditchoom.transport.loop.LoopPort
import com.ditchoom.transport.loop.Nanos
import com.ditchoom.transport.observedStall

/**
 * What the loop of this port shows at [now], read from the loop's own thread as a connection ends: the lateness of the
 * deadline that just ran (an idle timeout is one) or a pass that has run long, whichever is greater.
 */
@OptIn(InternalSocketApi::class)
internal fun LoopPort<*, *>.localStall(now: Nanos): LocalStall {
    val l = lateness(now)
    return observedStall(maxOf(l.latest, l.passRunningFor))
}
