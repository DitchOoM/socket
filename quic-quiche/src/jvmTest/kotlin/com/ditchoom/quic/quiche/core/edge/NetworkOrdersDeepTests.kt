package com.ditchoom.quic.quiche.core.edge

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The walk beyond what a pull request runs ([NetworkOrdersWalkTests]): four readings on the core's own parts, three of the wider alphabet,
 * and two readings over a real pair. Run by `:quic-quiche:networkWalkTest`, in the nightly run and in the full mode of the release run, not
 * by jvmTest. The counts are the walk's own size.
 */
class NetworkOrdersDeepTests {
    @Test
    fun everyOrderOfFourReadingsEndsOnTheNetworkNamedLast() {
        val report = walkOrders(0..4, NetworkOrdersRig()::connect)
        assertEquals(emptyList(), report.faults)
        assertEquals(1_596_034, report.orders)
    }

    @Test
    fun everyOrderOfThreeReadingsSaidApartOrOverASplitTunnelEndsOnTheNetworkNamedLast() {
        val report = walkOrders(0..3, NetworkOrdersRig()::connect, says = Says.entries)
        assertEquals(emptyList(), report.faults)
        assertEquals(243_162, report.orders)
    }

    @Test
    fun everyOrderOfTwoReadingsOverARealPairEndsOnTheNetworkNamedLast() {
        val report = walkOrders(0..2, NetworkOrdersPair(PairConnect.Plain)::connect)
        assertEquals(emptyList(), report.faults)
        assertEquals(4_890, report.orders)
    }

    @Test
    fun everyOrderOfTwoReadingsSaidApartOrOverASplitTunnelOverARealPairEndsOnTheNetworkNamedLast() {
        val report = walkOrders(0..2, NetworkOrdersPair(PairConnect.Plain)::connect, says = Says.entries)
        assertEquals(emptyList(), report.faults)
        assertEquals(9_788, report.orders)
    }
}
