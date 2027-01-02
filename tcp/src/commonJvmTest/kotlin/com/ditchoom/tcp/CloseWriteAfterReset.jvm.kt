@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.tcp.internal.seat.SeatTcpConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.channels.SelectionKey
import java.nio.channels.Selector

/**
 * The connection's channel is also registered with a selector of the test's own, which reports it readable once the reset is on
 * the socket (a reset makes a socket readable: the next read answers it). The connection's own loop is not asked, and nothing is read.
 */
internal actual suspend fun awaitResetLanded(client: TcpConnection) {
    val channel = (client.engine as SeatTcpConnection).nioChannel
    withContext(Dispatchers.IO) {
        Selector.open().use { selector ->
            channel.register(selector, SelectionKey.OP_READ)
            check(selector.select(30_000) > 0) { "the reset never reached the socket" }
        }
    }
}
