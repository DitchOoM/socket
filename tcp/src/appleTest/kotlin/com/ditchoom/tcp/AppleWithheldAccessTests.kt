package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.TransportFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

class AppleWithheldAccessTests {
    @Test
    fun aPathUnsatisfiedByAUsersSettingNamesTheAccessWithheld() {
        assertEquals(WithheldAccess.Known(NetworkAccess.CellularData), withheldAccess(1))
        assertEquals(WithheldAccess.Known(NetworkAccess.WifiData), withheldAccess(2))
        assertEquals(WithheldAccess.Known(NetworkAccess.LocalNetwork), withheldAccess(3))
    }

    @Test
    fun noReasonAndAnInactiveVpnAreNotAUsersSetting() {
        assertSame(WithheldAccess.None, withheldAccess(0))
        assertSame(WithheldAccess.None, withheldAccess(4))
    }

    @Test
    fun aDeniedLocalNetworkIsATypedConnectFailure() {
        val failure = WithheldAccess.Known(NetworkAccess.LocalNetwork).connectFailure(Dialed.Target(Dial("printer.local", 9100)))
        assertEquals(NetworkAccess.LocalNetwork, assertIs<TransportFailure.Connect.AccessDenied>(failure.failure).access)
    }

    @Test
    fun everyReasonNetworkFrameworkDeclaresIsAnsweredAndNoneIsInterfaceRestricted() {
        val answers = (0..4).map { withheldAccess(it) }
        assertEquals(
            listOf(NetworkAccess.CellularData, NetworkAccess.WifiData, NetworkAccess.LocalNetwork),
            answers.filterIsInstance<WithheldAccess.Known>().map { it.access },
        )
        assertEquals(2, answers.count { it === WithheldAccess.None })
    }
}
