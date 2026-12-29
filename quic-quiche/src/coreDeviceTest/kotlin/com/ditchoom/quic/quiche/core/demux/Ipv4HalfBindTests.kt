@file:OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.quic.quiche.core.loop.platformLinks
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkBind
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.Opened
import com.ditchoom.udp.WildcardStack
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.test.assertIs

/**
 * What the server's own socket does where nobody probes the IPv4 half first (every system but Apple's): the engine the server binds
 * with refuses a dual-stack wildcard on a port whose IPv4 half another socket holds, so `servedOnBothHalves` needs no probe there.
 */
class Ipv4HalfBindTests {
    @Test
    fun aDualStackWildcardIsRefusedWhereTheIpv4HalfIsHeld() {
        DatagramChannel.open(StandardProtocolFamily.INET).use { holder ->
            holder.bind(InetSocketAddress("0.0.0.0", 0))
            val port = (holder.localAddress as InetSocketAddress).port
            val spec = LinkSpec.of(LinkBind.Wildcard.of(WildcardStack.Dual).withPort(port), NetworkBinding.DefaultRoute)
            val asked = testNetStack.platformLinks().engine.open(spec)
            try {
                assertIs<DatagramRefusal.Address.InUse>(assertIs<Opened.Refused>(asked, "a dual-stack bind on a held IPv4 half").refusal)
            } finally {
                if (asked is Opened.Link) asked.link.close()
            }
        }
    }
}
