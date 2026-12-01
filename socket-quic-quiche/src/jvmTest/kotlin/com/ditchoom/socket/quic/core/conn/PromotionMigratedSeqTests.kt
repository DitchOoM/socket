package com.ditchoom.socket.quic.core.conn

import com.ditchoom.socket.quic.MigrateOutcome
import com.ditchoom.socket.quic.core.conn.PromotionIds.NEW_ID
import com.ditchoom.socket.quic.core.conn.PromotionIds.OTHER_ID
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

    /** quiche migrates on the id the probe linked: nothing is retired until the loop promotes. */
    @Test
    fun aMigrationOnTheProbesIdRetiresNothing() {
        val f = PromotionFixture()
        f.migrate()
        assertEquals(emptyList(), f.stub.retiredDcids, "an id in use was retired")
    }
}
