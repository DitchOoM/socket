package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.NetworkErrorDomain
import com.ditchoom.quic.quiche.NwChange
import com.ditchoom.transport.NetworkAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Network.framework's own word that the user withholds an access settles a connect as that denial, at once. */
class NwLifeWithheldTests {
    private fun refusedBy(
        pathStatus: Int,
        unsatisfied: Int,
    ): NwVerdict.Refused {
        val settled = assertIs<NwSettled.First>(NwLife().changed(NwChange(WAITING, 0, 0, pathStatus, unsatisfied)))
        return assertIs<NwVerdict.Refused>(settled.verdict)
    }

    @Test
    fun aWaitingConnectionWhosePathIsUnsatisfiedForTheLocalNetworkIsThatDenial() {
        val withheld = assertIs<NwWithheld.Access>(refusedBy(UNSATISFIED, LOCAL_NETWORK_DENIED).withheld)
        assertEquals(NetworkAccess.LocalNetwork, withheld.access)
    }

    @Test
    fun cellularAndWifiTurnedOffForTheAppAreDenialsOfTheirOwn() {
        assertEquals(NetworkAccess.CellularData, assertIs<NwWithheld.Access>(refusedBy(UNSATISFIED, 1).withheld).access)
        assertEquals(NetworkAccess.WifiData, assertIs<NwWithheld.Access>(refusedBy(UNSATISFIED, 2).withheld).access)
    }

    @Test
    fun anInactiveRequiredVpnOrNoReasonIsAMissingRouteNotADenial() {
        assertIs<NwWithheld.None>(refusedBy(UNSATISFIED, 4).withheld)
        assertIs<NwWithheld.None>(refusedBy(UNSATISFIED, 0).withheld)
    }

    @Test
    fun aWaitingConnectionWhosePathCanStillBeSatisfiedKeepsWaiting() {
        assertIs<NwSettled.Not>(NwLife().changed(NwChange(WAITING, 0, 0, SATISFIABLE, LOCAL_NETWORK_DENIED)))
    }

    /**
     * Network.framework waits, path satisfied, on a socket it cannot open for want of a descriptor (POSIX 24, seen in
     * a QUIC connect at the limit): it would wait until some other code closes one. The connect settles on it at once.
     */
    @Test
    fun aConnectionWaitingForADescriptorIsRefusedWithThatErrorNotLeftWaiting() {
        val settled = assertIs<NwSettled.First>(NwLife().changed(NwChange(WAITING, POSIX, EMFILE, SATISFIED, 0)))
        val refused = assertIs<NwVerdict.Refused>(settled.verdict)
        assertEquals(NetworkErrorDomain.Posix, refused.refusal.domain)
        assertEquals(EMFILE, refused.refusal.code)
        assertIs<NwSettled.First>(NwLife().changed(NwChange(WAITING, POSIX, ENFILE, SATISFIED, 0)))
    }

    @Test
    fun aConnectionWaitingOnAnyOtherErrorOfASatisfiedPathKeepsWaiting() {
        assertIs<NwSettled.Not>(NwLife().changed(NwChange(WAITING, POSIX, ENETDOWN, SATISFIED, 0)))
    }

    private companion object {
        const val POSIX = 1
        const val EMFILE = 24
        const val ENFILE = 23
        const val ENETDOWN = 50
        const val SATISFIED = 1
        const val WAITING = 1
        const val UNSATISFIED = 2
        const val SATISFIABLE = 3
        const val LOCAL_NETWORK_DENIED = 3
    }
}
