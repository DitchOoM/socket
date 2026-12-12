package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.io.loop.PollHandle
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.socketRefOf

internal actual fun siblingRef(sibling: Sibling): SocketRef {
    val handle = PollHandle.Descriptor(sibling.cell.descriptor())
    return socketRefOf { handle }
}
