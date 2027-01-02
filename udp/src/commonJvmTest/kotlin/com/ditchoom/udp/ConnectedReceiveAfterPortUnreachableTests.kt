package com.ditchoom.udp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.testshared.onAPortNoSystemHandsOut
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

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
            val port = portNobodyHolds()
            val client = UdpSocket.connect(Dial("127.0.0.1", port), bufferFactory = datagramMemory())
            try {
                withTimeout(15_000) {
                    // Nobody listens: the host answers each of these with ICMP port unreachable.
                    repeat(3) {
                        client.send(datagramOf(1))
                        delay(50)
                    }
                    DatagramChannel.open().use { server ->
                        server.bind(InetSocketAddress("127.0.0.1", port))
                        server.configureBlocking(false)
                        // Darwin and Linux report the earlier ICMP on a send and drop that one (Unreachable); Windows reports it on
                        // the receive. Either way the datagram that matters is sent once the error is out of the way.
                        while (client.send(datagramOf(2)) != DatagramSend.Sent) {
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

    /**
     * The fact is not lost with the swallowed error: where a host tells the socket on a send (Darwin, Linux) the send says
     * `Dropped.Unreachable`; where it tells it on a read (Windows) the read goes on, and the next send says the same. One answer
     * on every host, with nothing ended.
     */
    @Test
    fun theAbsenceOfThePeerIsToldByASendOnEveryHostWhereverTheHostFirstSaidIt() =
        runBlocking(Dispatchers.IO) {
            val client = UdpSocket.connect(Dial("127.0.0.1", portNobodyHolds()), bufferFactory = datagramMemory())
            try {
                withTimeout(15_000) {
                    var told = false
                    var rounds = 0
                    while (!told && rounds++ < 20) {
                        told = client.send(datagramOf(1)) == DatagramSend.Dropped.Unreachable
                        // A host that reports on the read has it consumed here; the read finds nothing else and gives up.
                        if (!told) withTimeoutOrNull(100) { client.receiveCopied() }
                    }
                    assertTrue(told, "twenty rounds of a send and a read against a port nobody holds, and no send said the path is gone")
                }
            } finally {
                client.close()
            }
        }

    private fun datagramOf(kind: Int) =
        BufferFactory.Default.allocate(4.bytes).also {
            it.writeInt(kind)
            it.resetForRead()
        }

    /**
     * A port nobody holds, among those no system hands out ([onAPortNoSystemHandsOut]): the system's own pick, given up, is the next outgoing
     * connection's. A port another process holds is passed over, so nobody answers a send here with anything but the host's own refusal.
     */
    private fun portNobodyHolds(): Int =
        onAPortNoSystemHandsOut { port ->
            try {
                DatagramChannel.open().use { it.bind(InetSocketAddress("127.0.0.1", port)) }
                port
            } catch (e: java.net.BindException) {
                null
            }
        }
}
