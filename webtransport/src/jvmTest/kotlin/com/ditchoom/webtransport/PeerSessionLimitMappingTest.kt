package com.ditchoom.webtransport

import com.ditchoom.http.h3.webtransport.WebTransportConnectFailure
import kotlin.test.Test
import kotlin.test.assertEquals

class PeerSessionLimitMappingTest {
    @Test
    fun theHttp3PeerSessionLimitIsTheNeutralTypedFailure() {
        assertEquals(WebTransportFailure.PeerSessionLimit(4), WebTransportConnectFailure.PeerSessionLimit(4).toNeutralFailure())
    }
}
