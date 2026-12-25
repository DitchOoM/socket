package com.ditchoom.quic.quiche.core.edge

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [NetworkOrdersVirtualTests]' walk, as far as three readings on the core's own parts, and two of the wider alphabet (the links and the name
 * said apart, both links up with one address, a VPN that leaves the peer out). The pull-request run keeps this under ten seconds; the
 * depths beyond it are [NetworkOrdersDeepTests]'. The counts are the walk's own size.
 */
class NetworkOrdersWalkTests {
    @Test
    fun everyOrderOfThreeReadingsEndsOnTheNetworkNamedLast() {
        val report = walkOrders(0..3, NetworkOrdersRig()::connect)
        assertEquals(emptyList(), report.faults)
        assertEquals(96_032, report.orders)
    }

    @Test
    fun everyOrderOfTwoReadingsSaidApartOrOverASplitTunnelEndsOnTheNetworkNamedLast() {
        val report = walkOrders(0..2, NetworkOrdersRig()::connect, says = Says.entries)
        assertEquals(emptyList(), report.faults)
        assertEquals(9_788, report.orders)
    }
}
