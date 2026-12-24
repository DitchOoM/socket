package com.ditchoom.quic.quiche.core.edge

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame

class IosStandbySourceTests {
    /** An iPhone's radios are claimed on demand; none is kept ready. */
    @Test
    fun anIphoneClaimsItsRadiosOnDemand() {
        assertSame<StandbySource>(AppleStandby, standbySourceOfThisRuntime)
        assertIs<StandbySource.Claimable>(standbySourceOfThisRuntime)
        assertFalse(standbySourceOfThisRuntime is StandbySource.Holdable)
    }
}
