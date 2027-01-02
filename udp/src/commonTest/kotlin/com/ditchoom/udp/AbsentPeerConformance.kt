package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.fail

/**
 * A receive that waits while the peer's host answers "port unreachable" to a datagram of the same socket goes on, and hears the peer
 * when it is there again. The socket is connected to a port that was free a moment ago; the peer then binds that very port.
 */
@OptIn(ExperimentalDatagramApi::class)
internal suspend fun assertAReceiveOutlivesAnAbsentPeer() =
    coroutineScope {
        val first = UdpSocket.bind(BindTo.at(IpAddress(HOST), LocalPort.Ephemeral), bufferFactory = datagramMemory())
        val port = first.localAddress.port
        // The port is free once this returned; a plain close does not promise that.
        assertSame(ShutdownReport.Clean.Confirmed, first.close(Shutdown.Immediate))
        val client =
            UdpSocket.connect(
                Dial(HOST, port.number),
                BindTo.at(IpAddress(HOST), LocalPort.Ephemeral),
                bufferFactory = datagramMemory(),
            )
        try {
            val own = client.localAddress.fold({ it }, { fail("the socket names no local address") })
            val received = async(start = CoroutineStart.UNDISPATCHED) { client.receiveCopied() }
            assertEquals(DatagramSend.Sent, client.send(datagramOf(1)))
            val peer = UdpSocket.bind(BindTo.at(IpAddress(HOST), LocalPort.At(port)), bufferFactory = datagramMemory())
            try {
                assertEquals(DatagramSend.Sent, peer.send(own, datagramOf(2)))
                val got = assertIs<CopiedReceive.Received>(received.await(), "the receive ended with the peer's absence")
                assertEquals(2, got.datagram.payload.remaining())
            } finally {
                peer.close()
            }
        } finally {
            client.close()
        }
    }

private fun datagramOf(size: Int) =
    BufferFactory.Default.allocate(size.bytes).also { buffer ->
        repeat(size) { buffer.writeByte(1) }
        buffer.resetForRead()
    }

private const val HOST = "127.0.0.1"
