package com.ditchoom.socket.quic.core.udp

import com.ditchoom.socket.loop.PollHandle
import com.ditchoom.socket.loop.SocketRef
import com.ditchoom.socket.loop.socketRefOf

internal actual fun siblingRef(sibling: Sibling): SocketRef {
    val handle = PollHandle.Descriptor(sibling.cell.descriptor())
    return socketRefOf { handle }
}
