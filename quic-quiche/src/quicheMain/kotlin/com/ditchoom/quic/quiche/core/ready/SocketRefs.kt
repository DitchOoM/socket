package com.ditchoom.quic.quiche.core.ready

import com.ditchoom.transport.loop.SocketRef

/** What a poller watches for a client's sockets: the carrying one's handle, and the second's while one is open. */
internal class SocketRefs(
    val carrying: SocketRef,
    val second: SocketRef,
)
