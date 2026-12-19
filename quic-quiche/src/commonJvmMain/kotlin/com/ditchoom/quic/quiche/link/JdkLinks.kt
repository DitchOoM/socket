@file:OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.link

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.JdkDatagramEngine
import java.nio.channels.DatagramChannel
import java.util.function.Supplier

/**
 * The JDK stack's links (Windows, or a process with no natives): `:udp`'s JDK engine, one channel per link, which the JDK's selector
 * watches. A second socket is a link of the same engine on a port of its own.
 */
internal actual fun jdkLinks(stack: NetStack.Jdk): NativeLinks =
    NativeLinks(
        JdkDatagramEngine(),
        { link -> if (channelOf(link).isOpen) SocketProbe.Open else SocketProbe.Closed },
        { current -> SocketRef(Supplier { channelOf(current()) }) },
    )

/** The channel under a link of the JDK engine: the one its selector watches. */
internal fun channelOf(link: DatagramLink): DatagramChannel = channelOf(link.waits)

/** The channel [waits] names: a JDK link waits on its channel. */
internal fun channelOf(waits: LinkWaits): DatagramChannel = (waits as LinkWaits.Channel).channel.channel() as DatagramChannel
