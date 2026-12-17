package com.ditchoom.quic.quiche.replay.conditions

import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A replay opens a real client socket and a real server socket on the host, and a sweep runs hundreds of them in one
 * process. A host with few ephemeral ports (a few thousand) runs out of them at once if a finished replay leaves its
 * sockets open: every later bind in the process then fails with address in use.
 */
class ReplaySocketsReleasedTests {
    @Test
    fun aFinishedReplayLeavesNoUdpSocketOpen() {
        assumeTrue("needs /proc to count the process's sockets", OpenUdpSockets.available)
        val before = OpenUdpSockets.now()
        for (seed in 1L..SEEDS) ConditionReplay(handshake(), seed).run()
        val left = OpenUdpSockets.now() - before.toSet()
        assertEquals(emptyList(), left, "UDP sockets still open after $SEEDS finished replays (${before.size} before)")
    }

    private fun handshake(): Conditions =
        Conditions(
            name = "sockets released",
            source = "synthetic",
            family = Family.V4,
            evidence = Evidence.BothEnds,
            start = NetUp(NetHandle(NetKind.Wifi, 1), Validation.Validated),
            echoEvery = 500.milliseconds,
            idleTimeout = 30.seconds,
            link =
                listOf(
                    LinkWindow.Flowing(Duration.ZERO, 2.seconds, DelayRange(15.milliseconds, 15.milliseconds), PerMille(0), PerMille(0)),
                ),
            os = emptyList(),
            runFor = 2.seconds,
        )

    private companion object {
        const val SEEDS = 3L
    }
}
