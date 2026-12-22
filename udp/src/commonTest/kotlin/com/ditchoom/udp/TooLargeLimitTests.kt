@file:OptIn(InternalIoApi::class, ExperimentalDatagramApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlin.test.Test
import kotlin.test.assertEquals

class TooLargeLimitTests {
    @Test
    fun withFragmentationAllowedTheMtuIsNoLimitSoNoneIsNamed() {
        assertEquals(0, refusedLimitBytes(Fragmentation.Allowed, 3_000, PayloadLimit.of(1_472)))
    }

    @Test
    fun withTheBitSetTheLimitTheSystemTellsNowIsNamedForADatagramOverIt() {
        assertEquals(1_472, refusedLimitBytes(Fragmentation.Forbidden, 3_000, PayloadLimit.of(1_472)))
    }

    @Test
    fun aDatagramWithinWhatTheSystemTellsIsNotOverItSoNoLimitIsNamed() {
        // The refusal came from something else (a small send buffer): naming the MTU would say the wrong thing.
        assertEquals(0, refusedLimitBytes(Fragmentation.Forbidden, 1_000, PayloadLimit.of(1_472)))
    }

    @Test
    fun whenTheSystemTellsNothingTheLimitIsUnknown() {
        assertEquals(0, refusedLimitBytes(Fragmentation.Forbidden, 3_000, PayloadLimit.Unknown))
    }

    @Test
    fun aLimitOnlyStepsDown() {
        val held = PayloadLimit.of(1_472)
        assertEquals(PayloadLimit.of(1_200), held.steppedDownTo(PayloadLimit.of(1_200)))
        assertEquals(held, held.steppedDownTo(PayloadLimit.of(9_000)))
        assertEquals(held, held.steppedDownTo(PayloadLimit.Unknown))
        assertEquals(PayloadLimit.of(1_200), PayloadLimit.Unknown.steppedDownTo(PayloadLimit.of(1_200)))
    }
}
