package com.ditchoom.socket.quic.replay.conditions

import com.ditchoom.socket.quic.core.life.ConnEnd
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Route changes the walks met at awkward moments, replayed against a real core client and server on virtual time: before
 * the handshake is confirmed, onto a link that holds every probe for seconds, under a downlink that carries nothing
 * back, and onto a link that never answers once an earlier move had landed.
 */
class RouteChangeConditionTests {
    /**
     * A route change after the handshake completes but before it is confirmed sends nothing from the new address until it
     * is (RFC 9000 §9: an endpoint MUST NOT initiate migration before the handshake is confirmed): the server's
     * HANDSHAKE_DONE and every acknowledgement of the client's 1-RTT packets are lost until [CONFIRMABLE]. The socket the
     * connection opened on keeps carrying, and the connection lives.
     */
    @Test
    fun aRouteChangeBeforeTheHandshakeIsConfirmedSendsNothingFromTheNewAddressBeforeIt() {
        val replayed = replayTwice(earlyRouteChange(), Expect.Survives(firstEchoWithin = IDLE))
        val early = replayed.clientSends.filterIndexed { i, at -> replayed.clientSendsMoved[i] && at < CONFIRMABLE }
        assertEquals(emptyList(), early, "datagrams left a moved socket before the handshake could be confirmed: ${replayed.describe()}")
    }

    /**
     * The route change of [aRouteChangeBeforeTheHandshakeIsConfirmedSendsNothingFromTheNewAddressBeforeIt] is held, not
     * refused: once the handshake is confirmed the move is asked, once, and the connection migrates to the new address.
     */
    @Test
    fun aRouteChangeBeforeTheHandshakeIsConfirmedIsAskedOnceAfterItAndLands() {
        val replayed = replayTwice(earlyRouteChange(), Expect.Survives(firstEchoWithin = IDLE))
        val moved = replayed.clientSends.filterIndexed { i, _ -> replayed.clientSendsMoved[i] }
        assertEquals(1, replayed.routeMoves(), "the held move was not asked exactly once: ${replayed.pathMarks}")
        assertTrue(moved.isNotEmpty() && moved.first() >= CONFIRMABLE, "moved sends ${moved.take(1)}: ${replayed.describe()}")
        assertTrue(moved.first() < CONFIRMABLE + ASKED_WITHIN, "asked ${moved.first() - CONFIRMABLE} after the confirmable point")
        assertEquals(1, replayed.pathMarks.count { it.phase == "Migrated" }, "the held move never landed: ${replayed.pathMarks}")
    }

    /**
     * The server's HANDSHAKE_DONE and every acknowledgement of the client's 1-RTT packets are lost until [CONFIRMABLE],
     * and the route alone moves at 300 ms, on the network the connection opened on.
     */
    private fun earlyRouteChange(): Conditions =
        base("A route change before the handshake is confirmed").copy(
            link =
                listOf(
                    LinkWindow.Flowing(Duration.ZERO, HANDSHAKE_FLIGHT_OUT, ONE_WAY, PerMille(0), PerMille(0)),
                    LinkWindow.Flowing(HANDSHAKE_FLIGHT_OUT, CONFIRMABLE, ONE_WAY, PerMille(0), PerMille(ALL)),
                    LinkWindow.Flowing(CONFIRMABLE, RUN_FOR, ONE_WAY, PerMille(0), PerMille(0)),
                ),
            os = listOf(OsEvent.Route(300.milliseconds, RouteFrom.Other("198.51.100.1"))),
        )

    /**
     * The new link holds every datagram sent on it for [HELD] and then delivers them in order, as an iPhone's cellular
     * attach did: the probes of the first attempts are answered late. The connection re-homes once and lives.
     */
    @Test
    fun aLinkThatHoldsProbesThroughItsAttachReHomesOnceAndLives() {
        val conditions =
            base("A new link that holds every probe through its attach").copy(
                link =
                    listOf(
                        LinkWindow.Flowing(Duration.ZERO, MOVE_AT - FADE, ONE_WAY, PerMille(0), PerMille(0)),
                        LinkWindow.Outage(MOVE_AT - FADE, MOVE_AT),
                        LinkWindow.Flowing(MOVE_AT, MOVE_AT + HELD, DelayRange(HELD, HELD), PerMille(0), PerMille(0)),
                        LinkWindow.Flowing(MOVE_AT + HELD, RUN_FOR, ONE_WAY, PerMille(0), PerMille(0)),
                    ),
                os = moveAt(MOVE_AT),
            )
        val replayed = replayTwice(conditions, Expect.Survives(firstEchoWithin = IDLE))
        assertEquals(1, replayed.routeMoves(), replayed.describe())
        assertEquals(1, replayed.pathMarks.count { it.phase == "Migrated" }, "nothing migrates again: ${replayed.pathMarks}")
    }

    /**
     * From [MOVE_AT] nothing the server sends reaches the client, on any path, while everything the client sends reaches
     * the server, which answers every probe. Nothing validates, and the connection ends on its own idle deadline.
     */
    @Test
    fun aDownlinkBlackoutEndsOnTheIdleDeadlineThoughTheServerHearsEveryProbe() {
        val conditions =
            base("A downlink blackout across a route change").copy(
                link =
                    listOf(
                        LinkWindow.Flowing(Duration.ZERO, MOVE_AT, ONE_WAY, PerMille(0), PerMille(0)),
                        LinkWindow.Flowing(MOVE_AT, RUN_FOR, ONE_WAY, PerMille(0), PerMille(ALL)),
                    ),
                os = moveAt(MOVE_AT),
            )
        val replayed = replayTwice(conditions, Expect.Ends(ConnEnd.NoUsablePath::class, notAfter = MOVE_AT + IDLE + 1.seconds))
        val ended = replayed.outcome as Outcome.Ended
        assertTrue(ended.at >= MOVE_AT + IDLE - echoEvery, "ended at ${ended.at}, before its idle deadline: ${replayed.describe()}")
        val probesOut = replayed.clientSends.filterIndexed { i, at -> replayed.clientSendsMoved[i] && at >= MOVE_AT }
        assertTrue(probesOut.isNotEmpty(), "no probe reached the wire: ${replayed.describe()}")
    }

    /**
     * A move that lands, then the active path dies and the route moves to a link that never answers: at least one probe
     * reaches the wire, none succeeds, and the connection ends on its own deadline, typed, never earlier.
     */
    @Test
    fun aDeadLinkAfterAMoveThatLandedEndsOnTheIdleDeadlineTyped() {
        val deadAt = MOVE_AT + 4.seconds
        val conditions =
            base("A move that lands, then a dead link").copy(
                link =
                    listOf(
                        LinkWindow.Flowing(Duration.ZERO, MOVE_AT, ONE_WAY, PerMille(0), PerMille(0)),
                        LinkWindow.Flowing(MOVE_AT, deadAt, ONE_WAY, PerMille(0), PerMille(0)),
                        LinkWindow.Outage(deadAt, RUN_FOR),
                    ),
                os =
                    moveAt(MOVE_AT) +
                        listOf(
                            OsEvent.Up(deadAt, NetUp(NetHandle(NetKind.Wifi, 2), Validation.Validated)),
                            OsEvent.Route(deadAt, RouteFrom.Other("198.51.100.2")),
                        ),
            )
        val replayed = replayTwice(conditions, Expect.Ends(ConnEnd.NoUsablePath::class, notAfter = deadAt + IDLE + 1.seconds))
        val ended = replayed.outcome as Outcome.Ended
        assertTrue(ended.at >= deadAt + IDLE - echoEvery, "ended at ${ended.at}, before its idle deadline: ${replayed.describe()}")
        assertEquals(
            1,
            replayed.pathMarks.count { it.phase == "Migrated" },
            "the first move landed, the second never: ${replayed.pathMarks}",
        )
        val probesOut = replayed.clientSends.filterIndexed { i, at -> replayed.clientSendsMoved[i] && at >= deadAt }
        assertTrue(probesOut.isNotEmpty(), "no probe of the second move reached the wire: ${replayed.describe()}")
    }

    private fun moveAt(at: Duration): List<OsEvent> =
        listOf(
            OsEvent.Up(at, NetUp(NetHandle(NetKind.Cellular, 1), Validation.Validated)),
            OsEvent.Route(at, RouteFrom.Other("198.51.100.1")),
        )

    private fun base(name: String): Conditions =
        Conditions(
            name = name,
            source = "synthetic",
            family = Family.V4,
            evidence = Evidence.BothEnds,
            start = NetUp(NetHandle(NetKind.Wifi, 1), Validation.Validated),
            echoEvery = echoEvery,
            idleTimeout = IDLE,
            link = emptyList(),
            os = emptyList(),
            runFor = RUN_FOR,
        )

    private companion object {
        val ONE_WAY = DelayRange(30.milliseconds, 30.milliseconds)

        /** After the server's handshake flight left (a one-way delay in), before its HANDSHAKE_DONE does. */
        val HANDSHAKE_FLIGHT_OUT = 50.milliseconds
        val CONFIRMABLE = 2.seconds

        /** How soon after [CONFIRMABLE] a held move leaves: the confirmation's own retransmit and a round trip. */
        val ASKED_WITHIN = 3.seconds
        val MOVE_AT = 5.seconds
        val FADE = 300.milliseconds
        val HELD = 3.seconds
        val IDLE = 5.seconds
        val RUN_FOR = 20.seconds
        val echoEvery = 200.milliseconds
        const val ALL = 1000
    }
}
