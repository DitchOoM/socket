package com.ditchoom.quic.quiche.link

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.quic.quiche.core.udp.BesideChannel
import com.ditchoom.quic.quiche.core.udp.BesideLink
import com.ditchoom.quic.quiche.core.udp.BesideLinks
import com.ditchoom.quic.quiche.core.udp.LinkBatchIo
import com.ditchoom.quic.quiche.core.udp.LinkProbe
import com.ditchoom.quic.quiche.core.udp.MAX_CACHED_TARGETS
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.openBesideChannel
import com.ditchoom.quic.quiche.toInetSocketAddress
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.JdkDatagramEngine
import java.nio.channels.DatagramChannel

/**
 * QUIC's io over the JDK engine's link on [channel], which QUIC opened with its own pin, DF and buffer policy: a second socket
 * is opened the same way ([openBesideChannel]) and wrapped in a link of its own.
 */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
internal fun linkOver(
    channel: DatagramChannel,
    maxCachedPeers: Int = MAX_CACHED_TARGETS,
): LinkBatchIo {
    val engine = JdkDatagramEngine()
    return LinkBatchIo(
        engine.adopt(channel),
        BesideLinks { carrying, bind, pin ->
            val address = bind.toInetSocketAddress() ?: return@BesideLinks BesideLink.Unsupported
            when (val opened = openBesideChannel(channelOf(carrying.link), address, pin)) {
                is BesideChannel.Made -> BesideLink.Made(engine.adopt(opened.channel), opened.local)
                is BesideChannel.Refused -> BesideLink.Refused(opened.thrown)
                is BesideChannel.Unpinnable -> BesideLink.Unpinnable
                is BesideChannel.Unsupported -> BesideLink.Unsupported
            }
        },
        LinkProbe { link -> if (channelOf(link).isOpen) SocketProbe.Open else SocketProbe.Closed },
        maxCachedPeers,
    )
}

/** The channel under a link of the JDK engine: the one its selector watches. */
@OptIn(InternalIoApi::class)
internal fun channelOf(link: DatagramLink): DatagramChannel = channelOf(link.waits)

/** The channel [waits] names: a JDK link waits on its channel. */
@OptIn(InternalIoApi::class)
internal fun channelOf(waits: LinkWaits): DatagramChannel = (waits as LinkWaits.Channel).channel.channel() as DatagramChannel
