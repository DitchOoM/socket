package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.io.Clocks
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.core.loop.Loops
import com.ditchoom.quic.quiche.core.time.ClockBase
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.MonotonicClock

/**
 * What a rig that builds loops, a server or a connect takes its time from. No rig has a default for it: a test says which clock it
 * runs on, or it does not compile. docs/design/TEST_CLOCKS.md says which one a test wants.
 */
internal interface RigClock : LoopClock {
    /** What the rig's deadlines, ages and traces read. */
    val clocks: Clocks
}

/** Why a test runs on the system's clock. */
internal enum class RealTime {
    /** Datagrams cross the kernel's loopback between two ends of ours, on loops with threads of their own. */
    LoopbackSocket,

    /** The other end is not ours: another implementation, another process or a host of the test harness. */
    ForeignPeer,

    /** What is proven is the operating system's own: a thread, a poller, a socket option. */
    OperatingSystem,

    /** It counts allocations, calls or the memory held while the real loops run. */
    Cost,

    /** It measures, and checks no bound of time. */
    Measurement,

    /** Nothing in it needs the system's clock: it is to run on a clock of the test's own. */
    ToConvert,
}

/** The one door of this module's tests to the system's clock: `CoreDefaultsCheck` rule TC refuses any other, and lists each file that opens it. */
internal class RealClock(
    val because: RealTime,
) : RigClock {
    override val clocks: Clocks get() = Clocks.System

    /** The process's shared client loops, which run on the system's clock. */
    val loops: Loops get() = Loops.Shared

    override fun now(): Nanos = MonotonicClock.now()

    override fun base(): ClockBase = MonotonicClock.base()
}
