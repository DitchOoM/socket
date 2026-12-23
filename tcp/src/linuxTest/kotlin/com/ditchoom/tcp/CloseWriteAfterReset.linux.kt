package com.ditchoom.tcp

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.time.Duration.Companion.seconds

/**
 * The reset is on its way until the kernel has put this socket in TCP_CLOSE: the socket itself is asked. A row of `/proc/net/tcp` with its
 * port can be another connection's: Linux gives one local port to connections of different destinations, and one in TIME_WAIT keeps its row
 * for a minute.
 */
internal actual suspend fun awaitResetLanded(client: TcpConnection) {
    val socket = client as LinuxTcpConnection
    withTimeoutOrNull(30.seconds) { while (socket.withDescriptorNow(::tcpStateOf) != TCP_CLOSE) yield() }
        ?: error("the peer aborted and no reset reached this socket: its TCP state is ${socket.withDescriptorNow(::tcpStateOf)}")
}

private const val TCP_CLOSE = 7 // include/net/tcp_states.h
