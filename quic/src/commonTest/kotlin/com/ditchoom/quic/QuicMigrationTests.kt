package com.ditchoom.quic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What a handshake says of moving is decided by three facts in one order: what this end chose, what its engine declares, what the peer
 * said. Every combination is named, so a case added to any of them cannot be left out.
 */
class QuicMigrationTests {
    @Test
    fun everyCombinationHasTheAnswerOfTheFirstThingTheApplicationCouldChange() {
        for (own in listOf(OwnMigration.Willing, OwnMigration.SwitchedOff)) {
            for (engine in listOf(MigrationSupport.Available, MigrationSupport.Unavailable)) {
                for (peer in listOf(PeerMigration.Allows, PeerMigration.Forbids)) {
                    val expected =
                        when {
                            own == OwnMigration.SwitchedOff -> QuicMigration.SwitchedOff
                            engine == MigrationSupport.Unavailable -> QuicMigration.EngineCannot
                            peer == PeerMigration.Forbids -> QuicMigration.PeerForbids
                            else -> QuicMigration.Possible
                        }
                    assertEquals(expected, quicMigrationOf(own, engine, peer), "$own, $engine, $peer")
                }
            }
        }
    }

    @Test
    fun aClientChoosesToMoveOrNeverAndAServerAllowsOrForbids() {
        assertEquals(OwnMigration.Willing, QuicClientOptions.Default.ownMigration())
        assertEquals(OwnMigration.Willing, QuicClientOptions.Default.withMigration(ClientMigration.WhenPossible).ownMigration())
        assertEquals(OwnMigration.SwitchedOff, QuicClientOptions.Default.withMigration(ClientMigration.Never).ownMigration())
        assertEquals(OwnMigration.Willing, QuicServerOptions.Default.ownMigration())
        assertEquals(OwnMigration.Willing, QuicServerOptions.Default.withMigration(ServerMigration.Allowed).ownMigration())
        assertEquals(OwnMigration.SwitchedOff, QuicServerOptions.Default.withMigration(ServerMigration.Forbidden).ownMigration())
    }

    @Test
    fun theDefaultsAreTheOnesTheWordsPromise() {
        assertEquals(ClientMigration.WhenPossible, QuicClientOptions.Default.migration)
        assertEquals(ServerMigration.Allowed, QuicServerOptions.Default.migration)
    }

    @Test
    fun anOptionsOfAClientThatBecomesAServerLetsItsClientsMove() {
        val asServer = QuicClientOptions.Default.withMigration(ClientMigration.Never).forServer()
        assertEquals(ServerMigration.Allowed, asServer.migration)
    }
}
