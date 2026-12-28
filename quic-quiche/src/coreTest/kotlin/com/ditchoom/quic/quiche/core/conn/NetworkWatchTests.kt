package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.LocalStall
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.core.path.NetworkStep
import com.ditchoom.quic.quiche.core.path.NetworkWatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

private val idleEnd = ConnEnd.IdleTimeout(LocalStall.Unsupported)

class NetworkWatchTests {
    private val watch = NetworkWatch(Nanos(0L), IdleTimeout.Never)

    /** A usable network, or another one under the socket's address, nudges the connection to send at once. */
    @Test
    fun aUsableOrChangedNetworkNudges() {
        assertEquals(NetworkStep.Nudge, watch.changed(NetworkChange.Usable))
        assertEquals(NetworkStep.Nudge, watch.changed(NetworkChange.Rehomed))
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

    /** A report of a network without the bound address, or of a pinned network gone, probes the socket and ends nothing. */
    @Test
    fun aNetworkWithoutTheBoundAddressOrAGonePinnedNetworkProbesAndIsNamedAtAnIdleEnd() {
        assertEquals(NetworkStep.Probe, watch.changed(NetworkChange.Moved))
        assertSame(ConnEnd.LocalAddressGone, watch.endOf(idleEnd))
        assertIs<ConnEnd.ByPeerTransport>(watch.endOf(ConnEnd.ByPeerTransport(QuicError.NoError)), "a peer's close says itself")
        assertEquals(NetworkStep.Probe, watch.changed(NetworkChange.PinnedLost))
        assertSame(ConnEnd.NetworkLost, watch.endOf(idleEnd))
    }

    /** A datagram from the peer, or a usable network, shows the network is there: an idle timeout is an idle timeout again. */
    @Test
    fun aSignOfLifeTakesTheStateBack() {
        watch.changed(NetworkChange.PinnedLost)
        watch.heard(Nanos(1L))
        assertSame(idleEnd, watch.endOf(idleEnd))
        watch.changed(NetworkChange.Moved)
        watch.changed(NetworkChange.Usable)
        assertSame(idleEnd, watch.endOf(idleEnd))
        watch.changed(NetworkChange.Gone)
        watch.heard(Nanos(1L))
        assertSame(idleEnd, watch.endOf(idleEnd))
    }
}
