@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.test.Test
import kotlin.test.assertEquals

class NetworkFactTests {
    @Test
    fun aNetworkIsNamedByItsKindAndNumberNeverByItsName() {
        val wifi = NetworkId.Link(NetworkKind.Wifi, 1)
        assertEquals(
            "Info network NetworkChanged(state=Routable(network=Wifi#1, internet=Unobserved))",
            NetworkChanged(NetworkState.Routable(wifi, InternetAccess.Unobserved)).toString(),
        )
        assertEquals("Warning network NetworkChanged(state=Offline)", NetworkChanged(NetworkState.Offline).toString())
    }
}
