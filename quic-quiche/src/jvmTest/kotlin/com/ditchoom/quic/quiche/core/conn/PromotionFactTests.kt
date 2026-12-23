package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.MigrateOutcome
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.PromotionIds.CONNECT_SOCKADDR
import com.ditchoom.quic.quiche.core.conn.PromotionIds.DATAGRAM
import com.ditchoom.quic.quiche.core.conn.PromotionIds.ELSEWHERE
import com.ditchoom.quic.quiche.core.conn.PromotionIds.INVALID_STATE
import com.ditchoom.quic.quiche.core.conn.PromotionIds.NEW_ID
import com.ditchoom.quic.quiche.core.conn.PromotionIds.OTHER
import com.ditchoom.quic.quiche.core.conn.PromotionIds.OTHER_ID
import com.ditchoom.quic.quiche.core.conn.PromotionIds.PAST_DARK
import com.ditchoom.quic.quiche.core.conn.PromotionIds.ROUNDS
import com.ditchoom.quic.quiche.core.conn.PromotionIds.THIRD
import com.ditchoom.quic.quiche.core.conn.PromotionIds.TURNS
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.path.MoveWanted
import com.ditchoom.quic.quiche.core.path.Need
import com.ditchoom.quic.quiche.core.path.SocketAsk
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.testshared.AllocationWindows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Once quiche migrated to a validated path the connection asks the loop to promote the new socket, and believes the
 * promotion only when the loop says it was made: until then the old path keeps its destination id and what it had in
 * flight, and a socket the loop loses first takes the connection back to the old path. On a [ConnRig] over
 * [StubQuicheApi] whose loop answers only what a test hands it; virtual time.
 */
class PromotionFactTests {
    /** The promotion the connection asked for is never answered: the old path's id is kept and its flight is not resent. */
    @Test
    fun anUnansweredPromotionKeepsTheOldPathsIdAndFlight() {
        val f = PromotionFixture()
        f.migrate()
        assertEquals(1, f.asks.count { it is SocketAsk.Promote }, "precondition: the migration asked for its promotion: ${f.asks}")
        f.rig.pass(f.now + 2)
        assertEquals(0, f.stub.requeuePathCount, "the old path's flight was resent before the loop promoted the new socket")
        assertEquals(emptyList(), f.stub.retiredPaths, "a path's id was retired before the loop promoted")
    }

    /** The loop's promotion settles the connection on the new path: the old path's flight is resent and its id retired. */
    @Test
    fun thePromotionTheLoopMadeRetiresTheOldPath() {
        val f = PromotionFixture()
        val ticket = f.migrate()
        f.work(PromotedWork(SocketTicket.FIRST))
        assertEquals(0, f.stub.requeuePathCount, "a promotion naming the old socket settled the landing")
        val probesBefore = f.stub.probeNowCount
        f.work(PromotedWork(ticket))
        assertEquals(1, f.stub.requeuePathCount, "the old path's flight is resent from the new one")
        assertEquals(listOf(CONNECT_SOCKADDR), f.stub.retiredPaths, "the old path's id, and only it, is retired")
        assertTrue(f.stub.probeNowCount > probesBefore, "what was requeued waited for quiche's next timer")
        f.work(PromotedWork(ticket))
        assertEquals(1, f.stub.requeuePathCount, "a second promotion of the same socket changed something")
    }

    /** The new socket is lost before the loop promoted it: quiche migrates back, on the old path's id, and the connection stays. */
    @Test
    fun aSocketLostWhileLandingMigratesBackToTheOldPath() {
        val f = PromotionFixture()
        val ticket = f.migrate()
        val probesBefore = f.stub.probeNowCount
        f.work(SecondLostWork(ticket))
        assertEquals(2, f.migrations, "the connection migrated back to the old path")
        val (to, back) = f.api.migratedTo
        assertTrue(to != CONNECT_SOCKADDR, "precondition: the first migration named the new path")
        assertEquals(CONNECT_SOCKADDR, back, "the way back named the path the connection was opened on")
        assertEquals(listOf(to), f.stub.retiredPaths, "the lost path's id is retired, the old path's kept")
        assertEquals(1, f.stub.requeuePathCount, "what the lost path had in flight is resent on the old one")
        assertTrue(f.stub.probeNowCount > probesBefore, "what was requeued waited for quiche's next timer")
        f.stub.connSendOnce = DATAGRAM
        f.work(TakeATurn())
        assertEquals(listOf(SocketTicket.FIRST), f.io.tickets, "a datagram after the way back left by another socket")
        f.work(PromotedWork(ticket))
        assertEquals(listOf(to), f.stub.retiredPaths, "a promotion after the loss settled the landing")
        assertEquals(emptyList(), f.rig.sink.ended, "a lost second socket ends no connection")
    }

    /** The new socket is lost before the loop promoted it, and quiche will not migrate back: no socket carries, so it ends. */
    @Test
    fun aSocketLostWhileLandingEndsTheConnectionWhenQuicheRefusesTheWayBack() {
        val f = PromotionFixture()
        f.stub.connMigrateOutcomes.addLast(MigrateOutcome.Migrated(NEW_ID))
        f.stub.connMigrateOutcomes.addLast(MigrateOutcome.Rejected(INVALID_STATE))
        val ticket = f.migrate()
        f.work(SecondLostWork(ticket))
        val end =
            f.rig.sink.ended
                .single()
        assertSame(ConnEnd.LocalAddressGone, end, "a landing quiche could not leave ended as something else")
    }

    /** A move wanted while landing asks for its socket only once the loop promoted the landing's. */
    @Test
    fun aMoveWantedWhileLandingAsksForItsSocketAfterThePromotion() {
        val f = PromotionFixture()
        val ticket = f.migrate()
        f.work(MoveWantedWork(MoveWanted(ELSEWHERE, RttPrior.CONFIGURED)))
        assertEquals(1, f.opens(), "a move asked for a socket before the landing's promotion: ${f.asks}")
        f.work(PromotedWork(ticket))
        assertEquals(2, f.opens(), "the move wanted while landing was asked once the landing settled: ${f.asks}")
        assertEquals(1, f.stub.requeuePathCount, "the landing settled before the next move was asked")
    }

    /**
     * An optional want while landing, a required one already held behind it, asks nothing and leaves the required one
     * held: once the landing settles the required want is asked.
     */
    @Test
    fun anOptionalWantWhileLandingLeavesTheRequiredOneHeld() {
        val f = PromotionFixture()
        val ticket = f.migrate()
        f.work(MoveWantedWork(MoveWanted(ELSEWHERE, RttPrior.CONFIGURED)))
        f.work(MoveWantedWork(MoveWanted(THIRD, RttPrior.CONFIGURED, need = Need.Optional)))
        f.work(PromotedWork(ticket))
        val opened = f.asks.filterIsInstance<SocketAsk.OpenBeside>().map { it.wanted.bind }
        assertEquals(listOf(OTHER, ELSEWHERE), opened, "an optional want while landing displaced the required one held behind it")
    }

    /** An idle timeout while an optional move's path is probed is the idle timeout it is: the carrying path still stood. */
    @Test
    fun anIdleTimeoutWhileAnOptionalMoveIsProbedIsAnIdleTimeout() {
        val f = PromotionFixture()
        f.work(MoveWantedWork(MoveWanted(OTHER, RttPrior.CONFIGURED, need = Need.Optional)))
        val ticket =
            f.asks
                .filterIsInstance<SocketAsk.OpenBeside>()
                .single()
                .ticket
        f.work(MovedWork(MoveTo(OTHER, RttPrior.CONFIGURED, ticket)))
        assertEquals(1, f.stub.probedSockAddrs.size, "precondition: the optional move's path is probed")
        f.stub.timedOut = true
        f.stub.closed = true
        f.work(TakeATurn())
        assertIs<ConnEnd.IdleTimeout>(
            f.rig.sink.ended
                .single(),
            "an idle timeout while an optional move probed read as no usable path",
        )
    }

    /**
     * quiche migrates back on another id than the old path was made with (a peer's Retire Prior To moved it): the id it
     * came back on carries, and only the lost path's id is retired, named by its path.
     */
    @Test
    fun aWayBackOnAnotherIdRetiresOnlyTheLostPathsId() {
        val f = PromotionFixture()
        f.stub.connMigrateOutcomes.addLast(MigrateOutcome.Migrated(NEW_ID))
        f.stub.connMigrateOutcomes.addLast(MigrateOutcome.Migrated(OTHER_ID))
        val ticket = f.migrate()
        f.work(SecondLostWork(ticket))
        val (to, back) = f.api.migratedTo
        assertEquals(CONNECT_SOCKADDR, back, "precondition: the way back named the path the connection was opened on")
        assertEquals(listOf(to), f.stub.retiredPaths, "the way back retired an id other than the lost path's")
        assertEquals(emptyList(), f.stub.retiredDcids, "an id was retired by a number the client kept")
    }

    /** The new socket is lost after the application closed: the close stands, and quiche is not migrated back. */
    @Test
    fun aSocketLostWhileLandingAfterACloseLeavesTheClose() {
        val f = PromotionFixture()
        f.stub.connMigrateOutcomes.addLast(MigrateOutcome.Migrated(NEW_ID))
        f.stub.connMigrateOutcomes.addLast(MigrateOutcome.Rejected(INVALID_STATE))
        val ticket = f.migrate()
        f.close()
        f.work(SecondLostWork(ticket))
        assertEquals(1, f.api.migratedTo.size, "a closing connection was asked to migrate back")
        assertEquals(0, f.stub.requeuePathCount, "a closing connection resent the lost path's flight")
        assertEquals(emptyList(), f.stub.retiredPaths, "a closing connection retired an id")
        assertTrue(ConnEnd.LocalAddressGone !in f.rig.sink.ended, "the loss replaced the application's close: ${f.rig.sink.ended}")
    }

    /** A move wanted once the application closed asks for no socket: quiche holds the close on the one it has. */
    @Test
    fun aMoveWantedAfterACloseAsksNothing() {
        val f = PromotionFixture()
        f.close()
        f.work(MoveWantedWork(MoveWanted(OTHER, RttPrior.CONFIGURED)))
        f.work(TakeATurn())
        assertEquals(0, f.opens(), "a closing connection asked for a socket: ${f.asks}")
    }

    /** A move held while landing asks for no socket once the application closed, when the landing then settles. */
    @Test
    fun aMoveHeldWhileLandingAsksNothingAfterAClose() {
        val f = PromotionFixture()
        val ticket = f.migrate()
        f.work(MoveWantedWork(MoveWanted(ELSEWHERE, RttPrior.CONFIGURED)))
        f.close()
        f.work(PromotedWork(ticket))
        f.work(TakeATurn())
        assertEquals(1, f.opens(), "a closing connection asked for a socket: ${f.asks}")
    }

    /**
     * A move held while landing is not remade each serve, and wakes nothing, however long the landing stands: past
     * the time a waiting move would turn final, a wake offered for it would fall due at once, pass after pass.
     *
     * Each connection's turns are measured in [ROUNDS] rounds, the two alternating, and judged by their least: a serve's
     * own allocation recurs every round, HotSpot's once-per-method work on the measuring thread does not (the thread
     * whose call counter asks for a method's compile resolves that class's string constants on its own count).
     */
    @Test
    fun aMoveHeldWhileLandingWakesNothing() {
        val held = PromotionFixture()
        val heldTicket = held.migrate()
        held.work(MoveWantedWork(MoveWanted(ELSEWHERE, RttPrior.CONFIGURED)))
        val plain = PromotionFixture()
        plain.migrate()
        plain.work(TakeATurn())
        held.runFor(PAST_DARK)
        assertEquals(1, held.opens(), "a move held while landing asked for a socket: ${held.asks}")
        // The two alternate in each round: phase 0 the held connection, 1 the plain one.
        val rounds =
            AllocationWindows.phasesOn(Thread.currentThread().id, ROUNDS, 2) { round ->
                held.turns(round, 0, TURNS)
                plain.turns(round, 1, TURNS)
            }
        assertTrue(
            rounds.smallest(0) - rounds.smallest(1) < TURNS,
            "a held move allocated each serve: rounds ${rounds.all(0).joinToString()} B over ${rounds.all(1).joinToString()} B",
        )
        held.work(PromotedWork(heldTicket))
        assertEquals(2, held.opens(), "the held move was asked once the landing settled: ${held.asks}")
    }
}
