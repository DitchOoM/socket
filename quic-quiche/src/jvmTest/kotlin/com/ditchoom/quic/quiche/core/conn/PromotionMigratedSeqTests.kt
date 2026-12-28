package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.QuichePathEventType
import com.ditchoom.quic.quiche.core.conn.PromotionIds.OTHER
import com.ditchoom.quic.quiche.core.conn.PromotionIds.PAST_DARK
import com.ditchoom.quic.quiche.core.path.MoveWanted
import com.ditchoom.quic.quiche.core.path.SocketAsk
import com.ditchoom.quic.quiche.core.time.RttPrior
import kotlin.test.Test
import kotlin.test.assertEquals

/** When quiche migrates a client whose path validated, and which ids that retires, on a [PromotionFixture]. */
class PromotionMigratedSeqTests {
    /** The path validates in the same wake its validation would be abandoned: the verdict is read first, and quiche migrates. */
    @Test
    fun aPathValidatedInTheWakeItsDeadlineFallsDueIsMigratedTo() {
        val f = PromotionFixture()
        f.work(moveWantedWork(MoveWanted(OTHER, RttPrior.CONFIGURED)))
        val ticket =
            f.asks
                .filterIsInstance<SocketAsk.OpenBeside>()
                .single()
                .ticket
        f.work(openedWork(MoveTo(OTHER, RttPrior.CONFIGURED, ticket)))
        f.now += PAST_DARK.inWholeNanoseconds
        f.events.addLast(QuichePathEventType.Validated)
        f.work(TakeATurn())
        assertEquals(1, f.migrations, "a path that answered at its deadline was abandoned")
        assertEquals(emptyList(), f.rig.sink.ended, "the move ended the connection")
    }

    /** The path validates after the application closed: the close stands, and nothing is migrated, asked or promoted. */
    @Test
    fun aPathValidatedAfterACloseIsNotMigratedTo() {
        val f = PromotionFixture()
        f.work(moveWantedWork(MoveWanted(OTHER, RttPrior.CONFIGURED)))
        val ticket =
            f.asks
                .filterIsInstance<SocketAsk.OpenBeside>()
                .single()
                .ticket
        f.work(openedWork(MoveTo(OTHER, RttPrior.CONFIGURED, ticket)))
        val asked = f.asks.size
        f.close()
        f.events.addLast(QuichePathEventType.Validated)
        f.runFor(PAST_DARK)
        assertEquals(0, f.migrations, "a closing connection was migrated")
        assertEquals(1, f.stub.probedSockAddrs.size, "a closing connection probed again")
        assertEquals(asked, f.asks.size, "a closing connection asked the loop: ${f.asks.drop(asked)}")
    }

    /** quiche migrates on the id the probe linked: nothing is retired until the loop promotes. */
    @Test
    fun aMigrationOnTheProbesIdRetiresNothing() {
        val f = PromotionFixture()
        f.migrate()
        assertEquals(emptyList(), f.stub.retiredPaths, "an id in use was retired")
    }
}
