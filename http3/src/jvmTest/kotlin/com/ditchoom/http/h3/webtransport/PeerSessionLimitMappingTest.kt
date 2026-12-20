@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.webtransport.WebTransportFailure

import kotlin.test.Test
import kotlin.test.assertEquals

class PeerSessionLimitMappingTest {
    @Test
    fun theHttp3PeerSessionLimitIsTheNeutralTypedFailure() {
        assertEquals(WebTransportFailure.PeerSessionLimit(4), WebTransportConnectFailure.PeerSessionLimit(4).toNeutralFailure())
    }
}
