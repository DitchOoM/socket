@file:OptIn(ExperimentalSansIoApi::class, InternalOutcomeApi::class)

package com.ditchoom.tcp

import com.ditchoom.outcome.End
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** A recording keeps a loss that a peer refused for good apart from any other loss, and reads it back as the same. */
class RecordedLossAdviceTests {
    @Test
    fun aLossRefusedForGoodIsRecordedAsSuchAndReadBackTheSame() {
        val plain = connectionEndOf(End.Lost(LossKind.NetworkGone))
        val forGood = connectionEndOf(End.Lost.refusedForGood(LossKind.NetworkGone))
        assertNotEquals(plain.code, forGood.code)
        assertEquals(forGood.code, ConnectionEnd.of(forGood.code, forGood.detail).code)
        assertEquals(plain.code, ConnectionEnd.of(plain.code, plain.detail).code)
    }
}
