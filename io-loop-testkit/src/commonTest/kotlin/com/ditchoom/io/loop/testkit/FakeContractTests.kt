package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.Poller

/** The fake poller keeps the contract it stands in for, on every target. */
class SpinPollerContractTests : PollerContract() {
    override fun poller(): Poller = SpinPoller()

    override fun source(poller: Poller): PollSource = (poller as SpinPoller).source()

    override val capabilities = setOf(PollerCapability.WriteReadiness, PollerCapability.FullSources { (it as SpinPoller).source() })
}

/** The reference loop, on the polling driver over the fake poller, keeps the loop contract on every target. */
class ReferenceLoopOnSpinPollerContractTests : LoopContract() {
    override fun poller(): Poller = SpinPoller()

    override fun loop(poller: Poller): LoopUnderTest = ReferenceLoop(poller).started()
}
