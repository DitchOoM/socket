package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.transport.loop.PollHandle
import com.ditchoom.transport.loop.SocketRef
import com.ditchoom.transport.loop.socketRefOf

internal actual fun siblingRef(sibling: Sibling): SocketRef {
    val handle = PollHandle.Descriptor(sibling.cell.descriptor())
    return socketRefOf { handle }
}
