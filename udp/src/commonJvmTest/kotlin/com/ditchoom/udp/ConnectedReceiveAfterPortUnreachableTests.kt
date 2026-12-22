package com.ditchoom.udp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A connected socket whose peer answered with ICMP port unreachable reads that error once, from its next receive (Windows:
 * `WSAECONNRESET`; Linux and Darwin: `ECONNREFUSED`). It says nothing about datagrams that come after: a peer that restarted
 * on the same port, which is every QUIC client whose server restarts, must still be heard. The error must not end the receive.
 */
@OptIn(ExperimentalDatagramApi::class)
class ConnectedReceiveAfterPortUnreachableTests {
    @Test
    fun aPeerThatRestartedOnTheSamePortIsHeardAfterTheErrorItsAbsenceDrew() =
        runBlocking(Dispatchers.IO) {
            val port = DatagramChannel.open().use { (it.bind(InetSocketAddress("127.0.0.1", 0)).localAddress as InetSocketAddress).port }
            val client = UdpSocket.connect(Dial("127.0.0.1", port))
            try {
                withTimeout(15_000) {
                    // Nobody listens: the host answers each of these with ICMP port unreachable.
                    repeat(3) {
                        client.send(BufferFactory.Default.allocate(4.bytes).also { b -> b.writeInt(1); b.resetForRead() })
                        delay(50)
                    }
                    DatagramChannel.open().use { server ->
                        server.bind(InetSocketAddress("127.0.0.1", port))
                        server.configureBlocking(false)
                        // Darwin and Linux report the earlier ICMP on a send and drop that one (PathGone); Windows reports it on
                        // the receive. Either way the datagram that matters is sent once the error is out of the way.
                        while (client.send(BufferFactory.Default.allocate(4.bytes).also { b -> b.writeInt(2); b.resetForRead() }) != DatagramSend.Sent) {
                            delay(10)
                        }
                        val seen = ByteBuffer.allocate(16)
                        var from: java.net.SocketAddress? = null
                        while (from == null) {
                            seen.clear()
                            from = server.receive(seen)
                            if (from == null) delay(10)
                        }
                        seen.flip()
                        server.send(seen, from)
                        val got = assertIs<CopiedReceive.Received>(client.receiveCopied(), "the restarted peer's answer")
                        assertEquals(2, got.datagram.payload.readInt(), "the echo of the second kind of datagram")
                    }
                }
            } finally {
                client.close()
            }
        }
}
