@file:OptIn(InternalQuicApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicSocketFault
import com.ditchoom.transport.DescriptorTable
import com.ditchoom.udp.UdpConnectError
import com.ditchoom.udp.UdpConnectException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * A socket open or a route probe refused for want of a descriptor names that, with the limit; any other refusal keeps
 * its cause. On a stock VM (`ulimit -n` 1024) about 957 QUIC connects succeeded and the rest ended as `NoUsablePath`
 * (the route probe's EMFILE, its cause dropped) or `OpenRefused(Unmapped)` (qnet's EMFILE, unnumbered).
 */
class OpenFaultTests {
    @Test
    fun qnetsFullDescriptorTablesAreNamed() {
        // qnet.h: QN_EMFILE 21, QN_ENFILE 22.
        assertEquals(DescriptorTable.Process, exhausted(openFaultOf(nativeRefusalOf(21))).table)
        assertEquals(DescriptorTable.System, exhausted(openFaultOf(nativeRefusalOf(22))).table)
    }

    @Test
    fun aRouteProbeRefusedForWantOfADescriptorIsNamed() {
        val probe = UdpConnectException(UdpConnectError.SocketUnavailable(EMFILE_ERRNO))
        val end = assertIs<QuicConnectionEnd.Network.SocketFailed>(unroutedEnd(RouteProbeFailure.ProbeRefused(probe)))
        assertEquals(DescriptorTable.Process, exhausted(end.fault).table)
    }

    @Test
    fun anyOtherRouteProbeRefusalKeepsItsCause() {
        val probe = UdpConnectException(UdpConnectError.NotPermitted(1))
        val end = assertIs<QuicConnectionEnd.Network.SocketFailed>(unroutedEnd(RouteProbeFailure.ProbeRefused(probe)))
        assertSame(probe, assertIs<QuicSocketFault.OpenRefused>(end.fault).thrown)
    }

    @Test
    fun aProbeWithNoRouteIsNoUsablePath() {
        val probe = UdpConnectException(UdpConnectError.Unreachable(101))
        assertEquals<QuicConnectionEnd>(QuicConnectionEnd.Network.NoUsablePath, unroutedEnd(RouteProbeFailure.ProbeRefused(probe)))
    }

    /** Network.framework's POSIX 24, as an Apple client's connection reports it, is an open refused for a descriptor. */
    @Test
    fun aNetworkFrameworkConnectionRefusedForADescriptorIsNamed() {
        val refused = assertIs<SocketOpenRefusal.Refused>(socketOpenRefusalOf(NetworkRefusal(NetworkErrorDomain.Posix, EMFILE_ERRNO)))
        assertEquals(DescriptorTable.Process, exhausted(refused.fault).table)
        assertIs<SocketOpenRefusal.NotARefusal>(socketOpenRefusalOf(NetworkRefusal(NetworkErrorDomain.Posix, 61)))
        assertIs<SocketOpenRefusal.NotARefusal>(socketOpenRefusalOf(NetworkRefusal(NetworkErrorDomain.Dns, EMFILE_ERRNO)))
    }

    private fun exhausted(fault: QuicSocketFault) = assertIs<QuicSocketFault.DescriptorsExhausted>(fault, "$fault").exhaustion
}

/** This host's `EMFILE`, as udp reports it: 24 on Linux, Android and Darwin, Winsock's 10024 on Windows. */
internal expect val EMFILE_ERRNO: Int
