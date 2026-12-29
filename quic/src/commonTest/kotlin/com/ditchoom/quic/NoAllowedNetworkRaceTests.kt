@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.transport.AttemptVerdict
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a choice of networks that got none means for the other addresses of a connect's race. */
class NoAllowedNetworkRaceTests {
    @Test
    fun onlyANetworkThatIsNotHereMayBeAnotherOneForTheNextAddress() {
        val dialed = Dialed.Target(Dial("example.com", 443))
        val goOn =
            NetworkRefusal.entries.filter {
                quicConnectVerdict(TransportException(TransportFailure.Connect.NoAllowedNetwork(dialed, it))) == AttemptVerdict.TryOthers
            }
        assertEquals(listOf(NetworkRefusal.NoneIsHere), goOn)
    }
}
