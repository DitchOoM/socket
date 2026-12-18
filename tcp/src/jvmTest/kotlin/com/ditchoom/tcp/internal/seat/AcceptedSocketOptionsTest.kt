@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.test.Test
import kotlin.test.assertEquals

/** A server's accepted connection takes the config's TCP options as a dialled one does: TCP_NODELAY is always on, on both ends. */
class AcceptedSocketOptionsTest {
    private fun noDelayOfAccepted(config: TransportConfig): Boolean =
        runBlocking {
            ServerSocketChannel.open().use { server ->
                server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                SocketChannel.open(server.localAddress).use {
                    val accepted = server.accept()
                    val link = SeatAcceptedTcpConnection(accepted, config)
                    try {
                        accepted.getOption(StandardSocketOptions.TCP_NODELAY)
                    } finally {
                        link.close()
                    }
                }
            }
        }

    @Test
    fun anAcceptedConnectionHasNoDelayByDefault() {
        assertEquals(true, noDelayOfAccepted(TransportConfig.Default.leaked()))
    }
}
