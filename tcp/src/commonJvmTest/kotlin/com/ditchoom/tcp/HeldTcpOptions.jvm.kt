@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.tcp.internal.seat.SeatTcpConnection
import java.net.StandardSocketOptions

internal actual fun prepareToReadTcpOptions() = Unit

internal actual suspend fun heldTcpOptions(connection: TcpConnection): HeldTcpOptions {
    val channel = (connection.engine as SeatTcpConnection).nioChannel
    return HeldTcpOptions(
        noDelay = channel.getOption(StandardSocketOptions.TCP_NODELAY),
        keepAlive = channel.getOption(StandardSocketOptions.SO_KEEPALIVE),
    )
}
