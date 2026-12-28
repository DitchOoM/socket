package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.quic.quiche.core.edge.OnSetupLane
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.testkit.flight.recordedBlocking

/** The process's stack, as the setup lane makes it: what a test's own loop set runs on. */
internal val testNetStack: NetStack by lazy { recordedBlocking { OnSetupLane.run { netStack } } }

/** One client loop of a test's own, in place of the process's, which keep the memory of the first connection they carried: the test closes it. */
internal fun loopOfItsOwn(because: RealTime): LoopSet = LoopSet(1, clock = RealClock(because), stack = testNetStack)
