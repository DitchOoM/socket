package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.transport.LocalStall
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

private val idleEnd = ConnEnd.IdleTimeout(LocalStall.Unsupported)

class NetworkWatchTests {
    private val watch = NetworkWatch()

    /** A usable or changed network nudges; a carrying socket reopened on it also has its path judged afresh. */
    @Test
    fun aUsableOrChangedNetworkNudges() {
        assertEquals(NetworkStep.Nudge, watch.changed(NetworkChange.Usable))
        assertEquals(NetworkStep.Nudge, watch.changed(NetworkChange.SecondRehomed))
        assertEquals(NetworkStep.NudgeAfresh, watch.changed(NetworkChange.Rehomed))
    }

    @Test
    fun noUsableNetworkWaitsAndAnIdleTimeoutDuringItIsNetworkLost() {
        assertEquals(NetworkStep.Wait, watch.changed(NetworkChange.Gone))
        assertSame(ConnEnd.NetworkLost, watch.endOf(idleEnd))
        assertIs<ConnEnd.ByPeerTransport>(watch.endOf(ConnEnd.ByPeerTransport(QuicError.NoError)), "a peer's close says itself")
    }

    @Test
    fun aUsableNetworkBackLeavesAnIdleTimeoutAsItIs() {
        watch.changed(NetworkChange.Gone)
        watch.changed(NetworkChange.Usable)
        assertSame(idleEnd, watch.endOf(idleEnd))
    }

    @Test
    fun aNetworkWithoutTheBoundAddressEnds() {
        assertEquals(NetworkStep.End, watch.changed(NetworkChange.Moved))
    }
}
