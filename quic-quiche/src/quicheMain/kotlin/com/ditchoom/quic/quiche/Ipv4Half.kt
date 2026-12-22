package com.ditchoom.quic.quiche

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.udp.Fragmentation
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkBind
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.Opened
import com.ditchoom.udp.Peering
import com.ditchoom.udp.PortShare
import com.ditchoom.udp.SocketBufferSizes
import com.ditchoom.udp.UdpBatching
import com.ditchoom.udp.WildcardStack

/**
 * Where the IPv4 half of a dual-stack wildcard port stands, asked of an IPv4 wildcard link (the engine's) before the dual-stack bind. On
 * Darwin a `[::]:P` bind succeeds while an `AF_INET` wildcard socket holds `0.0.0.0:P`, which then receives every IPv4
 * datagram for P (#450): so the port is drawn from the IPv4 table first, and a requested port whose IPv4 half is held
 * is refused as in use, as Linux's own bind refuses it.
 */
internal sealed interface Ipv4Half {
    /** The IPv4 half of [port] was free when probed; for a request of port 0, [port] is the one the probe drew. */
    class Free(
        val port: Int,
    ) : Ipv4Half

    /** An IPv4 socket holds the port. */
    data object Held : Ipv4Half

    /** The platform's own dual-stack bind refuses a held IPv4 half, so nothing was probed: bind [port] as asked. */
    class NotProbed(
        val port: Int,
    ) : Ipv4Half
}

/**
 * The IPv4 half of the wildcard [port], asked of an IPv4 wildcard link of [links]' engine, opened and closed for the answer; blocks
 * briefly. A refusal other than the port being held is no answer: nothing was probed, and the dual-stack bind decides alone.
 */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
internal fun ipv4HalfOf(
    links: NativeLinks,
    port: Int,
): Ipv4Half =
    when (val probe = links.engine.open(ipv4WildcardAt(port))) {
        is Opened.Link -> Ipv4Half.Free(probe.local.toPathKey().port).also { probe.link.close() }
        is Opened.Refused -> if (probe.refusal is DatagramRefusal.Address.InUse) Ipv4Half.Held else Ipv4Half.NotProbed(port)
    }

/** An IPv4-only wildcard socket at [port]: a bind of the IPv4 table alone, not the dual-stack wildcard a server's own socket is. */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
private fun ipv4WildcardAt(port: Int): LinkSpec =
    LinkSpec(
        bind = LinkBind.Wildcard(WildcardStack.V4, port),
        peering = Peering.AnyPeer,
        binding = NetworkBinding.DefaultRoute,
        share = PortShare.Alone,
        buffers = SocketBufferSizes.PlatformDefault,
        batching = UdpBatching.OneDatagramPerCall,
        fragmentation = Fragmentation.DontFragment,
    )
