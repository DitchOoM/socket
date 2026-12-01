package com.ditchoom.socket.quic.core.conn

import com.ditchoom.socket.quic.MigrateOutcome
import com.ditchoom.socket.quic.QuichePathEventType
import com.ditchoom.socket.quic.core.conn.PromotionIds.NEW_ID
import com.ditchoom.socket.quic.core.conn.PromotionIds.OTHER
import com.ditchoom.socket.quic.core.conn.PromotionIds.OTHER_ID
import com.ditchoom.socket.quic.core.conn.PromotionIds.PAST_DARK
import com.ditchoom.socket.quic.core.path.MoveWanted
import com.ditchoom.socket.quic.core.path.SocketAsk
import com.ditchoom.socket.quic.core.time.RttPrior
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which destination ids a client retires when quiche migrates it, on a [PromotionFixture]. */
class PromotionMigratedSeqTests {
    /** quiche migrates on another id than the probe linked: the probe's id is left linked to no path, so it is retired. */
    @Test
    fun aMigrationOnAnotherIdThanTheProbesRetiresTheProbesId() {
        val f = PromotionFixture()
        f.stub.connMigrateOutcomes.addLast(MigrateOutcome.Migrated(OTHER_ID))
        f.migrate()
        assertEquals(listOf(NEW_ID), f.stub.retiredDcids, "the probe's id stayed linked to no path")
    }

    /** The path validates in the same wake its validation would be abandoned: the verdict is read first, and quiche migrates. */
    @Test
    fun aPathValidatedInTheWakeItsDeadlineFallsDueIsMigratedTo() {
        val f = PromotionFixture()
        f.work(MoveWantedWork(MoveWanted(OTHER, RttPrior.CONFIGURED)))
        val ticket =
            f.asks
                .filterIsInstance<SocketAsk.OpenBeside>()
                .single()
                .ticket
        f.work(MovedWork(MoveTo(OTHER, RttPrior.CONFIGURED, ticket)))
        f.now += PAST_DARK.inWholeNanoseconds
        f.events.addLast(QuichePathEventType.Validated)
        f.work(TakeATurn())
        assertEquals(1, f.migrations, "a path that answered at its deadline was abandoned")
        assertEquals(emptyList(), f.rig.sink.ended, "the move ended the connection")
    }

    /** quiche migrates on the id the probe linked: nothing is retired until the loop promotes. */
    @Test
    fun aMigrationOnTheProbesIdRetiresNothing() {
        val f = PromotionFixture()
        f.migrate()
        assertEquals(emptyList(), f.stub.retiredDcids, "an id in use was retired")
    }
}
