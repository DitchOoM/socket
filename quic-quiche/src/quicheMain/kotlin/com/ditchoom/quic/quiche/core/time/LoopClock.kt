package com.ditchoom.quic.quiche.core.time

import com.ditchoom.io.LookClock
import com.ditchoom.io.loop.LoopTime

/** Whose clock a [LoopClock] reads: what a time libquiche stamps can be compared with. */
internal sealed interface ClockBase {
    /** The platform's monotonic clock as libquiche reads it: its send times are comparable with this clock's readings. */
    data object Libquiche : ClockBase

    /** A clock of its own, such as a test's virtual time: libquiche's send times are not comparable, so nothing is paced by them. */
    data object Own : ClockBase
}

/** The time, as an input, so a pass is a function of what it is given and tests drive time by hand. */
internal fun interface LoopClock : LoopTime {
    /** The base this clock counts on; a clock of its own unless it says it reads libquiche's. */
    fun base(): ClockBase = ClockBase.Own

    /** What wakes those who look at a loop on this clock from outside its thread: the process's time unless a test moves its own. */
    fun looks(): LookClock = LookClock.Process
}
