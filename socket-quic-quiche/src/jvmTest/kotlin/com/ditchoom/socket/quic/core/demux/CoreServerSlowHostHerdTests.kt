package com.ditchoom.socket.quic.core.demux

import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.testNetStack
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds

/**
 * The 1,024-connection herd on a host as slow as API 29's emulator was in CI run 47107028123, made on a fast machine: the
 * setup lane, which takes the connects one at a time, spends 12 ms on each (about 720 setups in that run's 10 s), so the
 * last setup ends at least 12.3 s after the first connect began. JVM only: an emulator is that slow host already.
 */
class CoreServerSlowHostHerdTests {
    @get:org.junit.Rule
    val noLeak: org.junit.rules.TestRule = NoServerLoopLeft()

    /** Client loops of this class's own, so connections it leaves ending never share a thread with another test's. */
    private val loops = LoopSet(2, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    /** Every connect completes and echoes and the server drops no Initial: the connects only wait their turn. */
    @Test
    fun aThousandAndTwentyFourConnectsWhoseSetupsTakeTwelveSecondsInAllEveryOneConnects() =
        echoHerd(1_024, loops, setupCost = 12.milliseconds)
}
