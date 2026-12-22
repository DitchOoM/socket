package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import java.io.IOException
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.StandardSocketOptions
import java.nio.channels.DatagramChannel

/**
 * The engine over the JDK's non-blocking [DatagramChannel]: JVM, Android and Windows, with no native library. It opens one
 * socket per [open], as a [JdkDatagramLink] one datagram per call, whose [com.ditchoom.io.datagram.DatagramLink.waits] is the
 * channel for the loop's selector.
 *
 * What it does not do, and says so when asked: [NetworkBinding] other than the default route ([DatagramRefusal.Pin.Unpinnable]),
 * [PortShare.BesideWildcard] ([DatagramRefusal.LinkRefusal.Broken.Unsupported]: the kernel's choice among sockets of one port is not a thing
 * the JDK's channel promises), and a second socket beside the first ([Beside.Unsupported]). Batching is always one datagram per
 * call, whatever [UdpBatching] says. [Fragmentation.DontFragment] sets the JDK's `IP_DONTFRAGMENT` where the JDK has it and is otherwise
 * not applied; the socket still opens.
 *
 * [factory] gives the one slot-sized scratch a full receive pass needs for its last slot, and nothing else.
 */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class, InternalSocketApi::class)
class JdkDatagramEngine(
    private val factory: BufferFactory = BufferFactory.Default,
    /** How many peers' addresses each link keeps, in each direction, before it starts over. */
    private val maxCachedPeers: Int = 256,
) : DatagramEngine {
    override fun open(spec: LinkSpec): Opened = openSocket(spec).told(spec)

    private fun openSocket(spec: LinkSpec): Opened {
        if (spec.binding != NetworkBinding.DefaultRoute) return Opened.Refused(DatagramRefusal.Pin.Unpinnable)
        if (spec.share != PortShare.Alone) return Opened.Refused(DatagramRefusal.LinkRefusal.Broken.Unsupported)
        val bind = if (spec.local.family == PeerFamily.Unknown) null else spec.local.toInetSocketAddress()
        val peer =
            when (val peering = spec.peering) {
                Peering.AnyPeer -> null
                is Peering.OnePeer -> peering.peer.toInetSocketAddress() ?: return Opened.Refused(DatagramRefusal.Address.Unavailable)
            }
        val family = spec.local.family
        val first =
            try {
                openChannel(spec, bind, peer, family)
            } catch (e: IOException) {
                return Opened.Refused(refusalOf(e, 0).forOpen())
            }
        // A reopened socket holds the same address and port the first one was given, even when the first asked for any port.
        val rebind = first.localAddress as? InetSocketAddress
        return linkOver(first, connectedTo = peer, fragmentation = spec.fragmentation) { old ->
            old.close()
            openChannel(spec, rebind, peer, family)
        }
    }

    /**
     * A link over [channel], which the caller opened and set up itself (bound, non-blocking, with its own pin, DF and buffer
     * policy), for an owner that keeps that policy and wants only the link. [reopening] closes the channel it is given and opens
     * the next one on the same address, as [LinkPaths.reopen] asks; it may throw [IOException].
     */
    fun adopt(
        channel: DatagramChannel,
        reopening: (DatagramChannel) -> DatagramChannel,
    ): Opened.Link = linkOver(channel, connectedTo = channel.remoteAddress as? InetSocketAddress, Fragmentation.Allowed, reopening)

    /**
     * A link over [channel] as [adopt] makes it, for an owner that never has the link re-opened in place (it moves to a socket
     * of a port of its own instead): a [LinkPaths.reopen] of it is refused.
     */
    fun adopt(channel: DatagramChannel): Opened.Link =
        adopt(channel) { throw IOException("this link is never re-opened in place: its owner moves to a new socket") }

    private fun linkOver(
        first: DatagramChannel,
        connectedTo: InetSocketAddress?,
        fragmentation: Fragmentation,
        reopening: (DatagramChannel) -> DatagramChannel,
    ): Opened.Link {
        val granted = grantedOf(first)
        val local = (first.localAddress as? InetSocketAddress)?.toPeerKey() ?: PeerKey.Unknown
        val link =
            JdkDatagramLink(
                initial = first,
                reopening = reopening,
                connected = connectedTo != null,
                factory = factory,
                maxCachedPeers = maxCachedPeers,
                fragmentation = fragmentation,
            )
        return Opened.Link(link, JdkLinkPaths(link), local, granted)
    }

    private fun openChannel(
        spec: LinkSpec,
        bind: InetSocketAddress?,
        peer: InetSocketAddress?,
        family: PeerFamily,
    ): DatagramChannel {
        val channel =
            when (family) {
                PeerFamily.V4 -> DatagramChannel.open(StandardProtocolFamily.INET)
                PeerFamily.V6 -> DatagramChannel.open(StandardProtocolFamily.INET6)
                PeerFamily.Unknown -> DatagramChannel.open()
            }
        var ready = false
        try {
            val sizes = spec.buffers
            if (sizes is SocketBufferSizes.Sized) {
                channel.setOption(StandardSocketOptions.SO_RCVBUF, sizes.receive.inWholeBytes.toInt())
                channel.setOption(StandardSocketOptions.SO_SNDBUF, sizes.send.inWholeBytes.toInt())
            }
            if (spec.fragmentation == Fragmentation.DontFragment) forbidFragmentation(channel)
            channel.bind(bind)
            if (peer != null) channel.connect(peer)
            channel.configureBlocking(false)
            ready = true
            return channel
        } finally {
            if (!ready) channel.close()
        }
    }

    private fun grantedOf(channel: DatagramChannel): GrantedSocketBuffers =
        try {
            GrantedSocketBuffers.Granted(
                send = channel.getOption(StandardSocketOptions.SO_SNDBUF).bytes,
                receive = channel.getOption(StandardSocketOptions.SO_RCVBUF).bytes,
            )
        } catch (unreported: IOException) {
            GrantedSocketBuffers.NotReported
        }

    /** Sets a boolean [option] on; the option's own type says what "on" is. */
    private fun <T> enable(
        channel: DatagramChannel,
        option: java.net.SocketOption<T>,
    ) {
        channel.setOption(option, option.type().cast(true))
    }

    /** Sets DF through the JDK's `IP_DONTFRAGMENT`, found by name because it is not in every JDK and Android level. */
    private fun forbidFragmentation(channel: DatagramChannel) {
        val option = channel.supportedOptions().firstOrNull { it.name() == "IP_DONTFRAGMENT" } ?: return
        try {
            enable(channel, option)
        } catch (refused: IOException) {
            // The option is there but this socket will not take it: it sends without DF.
        } catch (unsupported: UnsupportedOperationException) {
            // As above.
        }
    }
}

/**
 * This engine's one socket and no second beside it, except a re-open of the first on the same address. [reopen] is the
 * loop's, with the channel out of its selector: a channel still registered is not closed until its key is deregistered,
 * and the new one binds the same port.
 */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class, InternalSocketApi::class)
internal class JdkLinkPaths(
    private val link: JdkDatagramLink,
) : LinkPaths {
    override fun openBeside(
        local: PeerKey,
        binding: NetworkBinding,
    ): Beside = Beside.Unsupported

    override fun settleBeside(): Beside = Beside.Unsupported

    override fun promote() = Unit

    override fun reopen(): Reopened =
        when (val refusal = link.reopen()) {
            null -> Reopened.SameEndpoint
            DatagramRefusal.LinkRefusal.Closed -> Reopened.LinkClosed
            else -> Reopened.Refused(refusal.forOpen())
        }

    override fun closeSecond() = Unit
}
