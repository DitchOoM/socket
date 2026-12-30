@file:OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.link

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi

/** How a client's sockets are set up. */
internal enum class ClientSockets {
    ConnectedToPeer,

    /** Connected, and the address each leaves from is its path's to choose and to change (Network.framework): none is asked for. */
    ConnectedAlongThePath,

    /** Unconnected, naming the peer on each send. */
    UnconnectedNamingPeer,
}

/**
 * What a stack opens its links with: [engine] opens them, and [probe] says whether the socket under one is still open. The
 * platform's engines are `:udp`'s: qnet's (macOS, Linux, Android), epoll (Kotlin/Native Linux), Network.framework with POSIX
 * sockets (Apple) and the JDK's channels (Windows, or a process without natives).
 */
@OptIn(InternalDatagramLoopApi::class)
internal class NativeLinks(
    val engine: DatagramEngine,
    val probe: (DatagramLink) -> SocketProbe,
    /** What the loop's poller watches: read each time the socket is added or removed, so a socket that changed under it is the one watched. */
    val watch: (() -> LinkWaits) -> SocketRef,
    /**
     * Whether a client's sockets are opened unconnected and name the peer on each batch. Only where a connected socket's batch send can
     * wait for kernel memory (macOS: `sendmsg_x` on a connected datagram socket sleeps, an unconnected one takes the per-message path
     * that returns ENOBUFS instead).
     */
    val clients: ClientSockets = ClientSockets.ConnectedToPeer,
)

/**
 * The links this platform's native stack opens: qnet's engine on a JVM, Kotlin/Native Linux's epoll engine, and Apple's Network.framework
 * and POSIX engine. They are asked for with the native stack in hand, which a process on the JDK's (Windows) never has; one that does not
 * mind which stack it runs on asks its own for `platformLinks()`.
 */
internal expect fun nativeLinks(stack: NetStack.Native): NativeLinks

/** The links of the JDK stack (Windows, or a process without natives): the JDK engine's channels, which the JDK's selector watches. */
internal expect fun jdkLinks(stack: NetStack.Jdk): NativeLinks
