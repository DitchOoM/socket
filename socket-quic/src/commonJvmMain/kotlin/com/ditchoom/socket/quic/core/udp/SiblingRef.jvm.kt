package com.ditchoom.socket.quic.core.udp

import com.ditchoom.socket.loop.SocketRef
import java.util.function.IntSupplier

internal actual fun siblingRef(sibling: Sibling): SocketRef {
    val fd = sibling.cell.descriptor()
    return SocketRef(IntSupplier { fd })
}
