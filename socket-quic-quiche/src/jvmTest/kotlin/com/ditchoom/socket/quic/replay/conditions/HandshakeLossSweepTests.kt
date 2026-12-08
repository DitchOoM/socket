package com.ditchoom.socket.quic.replay.conditions

import com.ditchoom.socket.quic.HandshakePacing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The deterministic handshake under loss, seed by seed: how many handshakes complete and how long they take, at 10, 20
 * and 30 % loss each way and one way. The numbers print (`SWEEP`), so a change to quiche's loss recovery can be set
 * against the last run; the assertion is that no seed is left without a handshake at these rates.
 */
class HandshakeLossSweepTests {
    @Test
    fun handshakesThrough10PercentTwoWayLossComplete() = sweep("TwoWay 10%", 100, 100, HandshakePacing.Adaptive())

    @Test
    fun handshakesThrough10PercentClientToServerOnlyLossComplete() = sweep("ClientToServerOnly 10%", 100, 0, HandshakePacing.Adaptive())

    @Test
    fun handshakesThrough10PercentServerToClientOnlyLossComplete() = sweep("ServerToClientOnly 10%", 0, 100, HandshakePacing.Adaptive())

    @Test
    fun rfc9002HandshakesThrough10PercentTwoWayLossComplete() = sweep("TwoWay 10%", 100, 100, HandshakePacing.Rfc9002)

    @Test
    fun handshakesThrough20PercentTwoWayLossComplete() = sweep("TwoWay 20%", 200, 200, HandshakePacing.Adaptive())

    @Test
    fun handshakesThrough20PercentClientToServerOnlyLossComplete() = sweep("ClientToServerOnly 20%", 200, 0, HandshakePacing.Adaptive())

    @Test
    fun handshakesThrough20PercentServerToClientOnlyLossComplete() = sweep("ServerToClientOnly 20%", 0, 200, HandshakePacing.Adaptive())

    @Test
    fun handshakesThrough30PercentTwoWayLossComplete() = sweep("TwoWay 30%", 300, 300, HandshakePacing.Adaptive())

    @Test
    fun handshakesThrough30PercentClientToServerOnlyLossComplete() = sweep("ClientToServerOnly 30%", 300, 0, HandshakePacing.Adaptive())

    @Test
    fun handshakesThrough30PercentServerToClientOnlyLossComplete() = sweep("ServerToClientOnly 30%", 0, 300, HandshakePacing.Adaptive())

    /** One test a configuration: a replay's recording is held until its test ends, and hundreds of them outgrow the JVM's direct memory. */
    private fun sweep(
        name: String,
        toPeer: Int,
        fromPeer: Int,
        pacing: HandshakePacing,
    ) {
        val times = ArrayList<Duration>()
        for (seed in SEEDS) {
            ConditionReplay(link(toPeer, fromPeer, pacing), seed)
                .run()
                .established
                .firstOrNull()
                ?.let { times += it }
        }
        times.sort()

        fun at(fraction: Double) = times.getOrNull(((times.size - 1) * fraction).toInt())?.inWholeMilliseconds
        println(
            "SWEEP $name ${pacing::class.simpleName}: completed ${times.size}/${SEEDS.count()} " +
                "p50=${at(0.5)}ms p90=${at(0.9)}ms p99=${at(0.99)}ms max=${times.lastOrNull()?.inWholeMilliseconds}ms",
        )
        assertEquals(SEEDS.count(), times.size, "$name: every seed completes its handshake")
    }

    private fun link(
        toPeer: Int,
        fromPeer: Int,
        pacing: HandshakePacing,
    ): Conditions {
        val delay = DelayRange(15.milliseconds, 15.milliseconds)
        return Conditions(
            name = "loss $toPeer/$fromPeer: a handshake on Wi-Fi",
            source = "synthetic",
            family = Family.V4,
            evidence = Evidence.BothEnds,
            start = NetUp(NetHandle(NetKind.Wifi, 1), Validation.Validated),
            echoEvery = 500.milliseconds,
            idleTimeout = 30.seconds,
            link = listOf(LinkWindow.Flowing(Duration.ZERO, RUN_FOR, delay, PerMille(toPeer), PerMille(fromPeer))),
            os = emptyList(),
            runFor = RUN_FOR,
            handshakePacing = pacing,
        )
    }

    private companion object {
        val RUN_FOR = 12.seconds
        val SEEDS = 1L..SEED_COUNT
        const val SEED_COUNT = 200L
    }
}
