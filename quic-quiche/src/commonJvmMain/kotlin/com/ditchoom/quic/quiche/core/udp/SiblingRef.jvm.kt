package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.transport.loop.SocketRef
import java.util.function.IntSupplier

internal actual fun siblingRef(sibling: Sibling): SocketRef {
    val fd = sibling.cell.descriptor()
    return SocketRef(IntSupplier { fd })
}
