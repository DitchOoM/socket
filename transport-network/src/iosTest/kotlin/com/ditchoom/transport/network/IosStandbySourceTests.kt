package com.ditchoom.transport.network

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame

class IosStandbySourceTests {
    /** An iPhone's radios are claimed on demand; none is kept ready. */
    @Test
    fun anIphoneClaimsItsRadiosOnDemand() {
        assertSame<StandbySource>(AppleStandby, standbySourceOfThisDevice)
        assertIs<StandbySource.Claimable>(standbySourceOfThisDevice)
        assertFalse(standbySourceOfThisDevice is StandbySource.Holdable)
    }
}
