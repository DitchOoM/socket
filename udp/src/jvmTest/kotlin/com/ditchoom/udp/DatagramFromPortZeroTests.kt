package com.ditchoom.udp

import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Port 0 is no address a caller could answer: such a datagram is passed over, as on the other platforms, and the ones after it are delivered. */
@OptIn(ExperimentalDatagramApi::class)
class DatagramFromPortZeroTests {
    @Test
    fun aDatagramFromPortZeroIsPassedOverAndTheNextOneIsDelivered() {
        val channel = AnyPeerNioDatagramChannel(SendersInOrder(listOf(0, 9)), InternedJvmSocketAddress(InetSocketAddress("127.0.0.1", 1)))
        val received = assertIs<CopiedReceive.Received>(runBlocking { channel.receiveCopied() })
        assertEquals(9, received.datagram.peer.port.number)
        channel.close()
    }

    /** A socket whose reads answer one byte from each of [ports] in turn. */
    private class SendersInOrder(
        ports: List<Int>,
    ) : StubDatagramChannel() {
        private val left = ArrayDeque(ports)

        override fun receive(dst: ByteBuffer): SocketAddress {
            dst.put(1)
            return InetSocketAddress("127.0.0.1", left.removeFirst())
        }

        override fun implCloseSelectableChannel() = Unit
    }
}
