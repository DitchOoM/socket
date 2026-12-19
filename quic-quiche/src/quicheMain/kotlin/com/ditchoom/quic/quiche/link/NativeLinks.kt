@file:OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.link

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi

/** How a client's sockets are set up: connected to the peer, or unconnected and naming it on each send. */
internal enum class ClientSockets { ConnectedToPeer, UnconnectedNamingPeer }

/** What a platform's native stack opens links with: an engine, or nothing. */
@OptIn(InternalDatagramLoopApi::class)
internal sealed interface NativeLinks {
    data object Absent : NativeLinks

    /** [engine] opens the links, and [probe] says whether the socket under one is still open. */
    class Engine(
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
    ) : NativeLinks
}

/** The links this platform's native stack can open: Kotlin/Native Linux's epoll engine, and Apple's Network.framework and POSIX engine. */
internal expect fun nativeLinks(): NativeLinks
