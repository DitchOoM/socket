package com.ditchoom.socket.quic.core.ready

import com.ditchoom.socket.loop.SocketRef

/** What a poller watches for a client's sockets: the carrying one's handle, and the second's while one is open. */
internal class SocketRefs(
    val carrying: SocketRef,
    val second: SocketRef,
)
