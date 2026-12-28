package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.core.path.PathNews
import com.ditchoom.quic.quiche.core.udp.SocketPin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The path stops answering, the other radio is asked for, and then the socket dies too, as when a phone leaves its Wi-Fi: the
 * claim made for the silence serves the connection without a socket, whatever of the move was under way. Virtual time.
 */
class SocketGoneWhileSilentTests {
    /** The socket dies before the other network is there: it is carried on as soon as that one attaches, on the one claim. */
    @Test
    fun theNetworkAskedForCarriesAConnectionThatLostItsSocketMeanwhile() {
        for (dies in listOf(Duration.ZERO, 500.milliseconds, 2.seconds, 6.seconds)) {
            onDemand { run ->
                val pair = run.pair
                pair.defaultDark = true
                pair.runUntil(within = 10.seconds) { run.standby.holds == 1 }
                pair.runFor(dies)
                pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
                pair.runFor(1.seconds)
                assertIs<EdgeEnd.Open>(pair.client.connection.end(), "died $dies after the claim")
                assertIs<PathNews.Silent>(
                    pair.client.parts.news
                        .read(),
                )
                run.standby.attach()
                val from = pair.now()
                pair.runUntil(within = 10.seconds) { run.carried.pin is SocketPin.Network }
                val took = pair.now() - from
                assertTrue(took <= SOON.inWholeNanoseconds, "carried ${took / 1_000_000} ms after it attached, dead $dies after the claim")
                assertEquals(1, run.standby.holds, "claimed again")
                assertEquals(0, run.standby.releases, "let go of the network that carries")
                run.returned()
                pair.runFor(1.seconds)
                assertEquals(1, run.standby.releases)
            }
        }
    }

    /** The late answer's own second socket is being opened, or its path validated, when the carrying one dies: it carries. */
    @Test
    fun theSocketAskedForALateAnswerCarriesAtOnceWhenTheCarryingOneDies() =
        onDemand { run ->
            val pair = run.pair
            run.standby.attach()
            pair.defaultDark = true
            pair.runUntil(within = 10.seconds) { run.pinned == 1 }
            assertIs<PathNews.Late>(
                pair.client.parts.news
                    .read(),
                "precondition",
            )
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = SOON) { run.carried.pin is SocketPin.Network }
            assertEquals(1, run.pinned, "a second socket was asked of the same network")
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    /** What arrives, or falls due, once the socket is gone makes the path neither answering nor late, until another socket carries. */
    @Test
    fun aPathWithoutASocketIsSilentAndNeverLate() =
        onDemand { run ->
            val pair = run.pair
            pair.refuseOpens = true
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            repeat(50) {
                pair.runFor(100.milliseconds)
                assertIs<PathNews.Silent>(
                    pair.client.parts.news
                        .read(),
                )
            }
            assertEquals(
                1L,
                pair.client.parts.news
                    .told()
                    .silences,
            )
            pair.refuseOpens = false
            run.standby.attach()
            pair.runUntil(within = 10.seconds) {
                pair.client.parts.news
                    .read() is PathNews.Answering
            }
        }

    /**
     * On mobile the way back to a slow Wi-Fi is asked, which answers too late to be worth leaving mobile for. Then mobile's socket dies:
     * now the slow one is better than none, and is not given up for its slowness.
     */
    @Test
    fun aWayBackTooSlowToTakeIsTakenOnceTheSocketIsGone() =
        onDemand { run ->
            val pair = run.pair
            run.standby.attach()
            run.onStandby()
            pair.defaultDark = false
            pair.defaultSlower = 900.milliseconds
            val asked = run.unpinned
            pair.runUntil(within = 30.seconds) { run.unpinned > asked && pair.clientSockets == 2 }
            pair.runFor(100.milliseconds)
            assertIs<SocketPin.Network>(run.carried.pin, "precondition")
            run.standby.detach()
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = 3.seconds) { run.carried.pin is SocketPin.Default }
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    private fun onDemand(body: suspend (StandbyRun) -> Unit) =
        standbyRun(
            STANDBY_OPTIONS
                .withStandbyLink(StandbyLink.OnDemand)
                .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout),
            attached = false,
        ) { run ->
            run.pair.runFor(3.seconds)
            body(run)
        }

    private companion object {
        /** A few round trips of the pair's 60 ms, and no rung of the ladder's waits. */
        val SOON = 240.milliseconds
    }
}
