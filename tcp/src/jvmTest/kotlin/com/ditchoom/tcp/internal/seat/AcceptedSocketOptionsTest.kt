@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.leakkit.leaked
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.test.Test
import kotlin.test.assertEquals

/** A server's accepted connection takes the config's TCP options as a dialled one does: `withNoDelay` means no delay on both ends. */
class AcceptedSocketOptionsTest {
    private fun noDelayOfAccepted(config: TransportConfig): Boolean =
        runBlocking {
            ServerSocketChannel.open().use { server ->
                server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                SocketChannel.open(server.localAddress).use {
                    val accepted = server.accept()
                    val link = SeatAcceptedTcpConnection(accepted, TcpConfig.client(config))
                    try {
                        accepted.getOption(StandardSocketOptions.TCP_NODELAY)
                    } finally {
                        link.close()
                    }
                }
            }
        }

    @Test
    fun anAcceptedConnectionHasNoDelayWhenTheConfigAsksForIt() {
        assertEquals(
            true,
            noDelayOfAccepted(TcpConfig.client(TransportConfig.Default.leaked(), options = TcpOptions.Default.withNoDelay()).transport),
        )
    }

    @Test
    fun anAcceptedConnectionKeepsTheDefaultWhenTheConfigDoesNotAsk() {
        assertEquals(false, noDelayOfAccepted(TransportConfig.Default.leaked()))
    }
}
