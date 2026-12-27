@file:OptIn(InternalQuicApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.DescriptorTable
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicSocketFault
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
        assertEquals<QuicConnectionEnd>(QuicConnectionEnd.Network.Gone.NoPathLeft, unroutedEnd(RouteProbeFailure.ProbeRefused(probe)))
    }

    private fun exhausted(fault: QuicSocketFault) = assertIs<QuicSocketFault.DescriptorsExhausted>(fault, "$fault").exhaustion
}

/** This host's `EMFILE`, as udp reports it: 24 on Linux, Android and Darwin, Winsock's 10024 on Windows. */
internal expect val EMFILE_ERRNO: Int
