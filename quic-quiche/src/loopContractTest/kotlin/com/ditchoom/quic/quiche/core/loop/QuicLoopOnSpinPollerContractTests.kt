package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.testkit.LoopContract
import com.ditchoom.io.loop.testkit.LoopUnderTest
import com.ditchoom.io.loop.testkit.SpinPoller

/** QUIC's loop keeps the loop contract over a poller with no operating system under it, on every target. */
class QuicLoopOnSpinPollerContractTests : LoopContract() {
    override fun poller(): Poller = SpinPoller()

    override fun loop(poller: Poller): LoopUnderTest = QuicLoopUnderTest(poller)
}
