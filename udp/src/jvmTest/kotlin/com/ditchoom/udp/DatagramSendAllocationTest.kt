package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The runtime witness for the send path's allocation promise: a send on a real socket allocates nothing per datagram, one-peer or
 * any-peer, and the answer is one of the shared [DatagramSend] values. Held to exact zero over the smallest of
 * [AllocationWindows.WINDOWS] windows of 1000 sends, nowhere near the >= 16 bytes per datagram that a per-send view, answer or
 * option object would cost.
 */
@OptIn(ExperimentalDatagramApi::class)
class DatagramSendAllocationTest {
    @Test
    fun aSendAllocatesNothingPerDatagram() =
        runBlocking {
            val receiver = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val anyPeer = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val onePeer = UdpSocket.connect(Dial("127.0.0.1", receiver.localAddress.port.number))
            try {
                val payload = BufferFactory.Default.allocate(64.bytes)
                repeat(64) { payload.writeByte(1) }
                payload.resetForRead()
                val to = receiver.localAddress
                val n = 1000
                var sent = 0L
                repeat(20) {
                    for (i in 0 until n) if (anyPeer.send(to, payload) === DatagramSend.Sent) sent++
                    for (i in 0 until n) if (onePeer.send(payload) === DatagramSend.Sent) sent++
                }
                val anyBytes =
                    AllocationWindows.smallestOf {
                        for (i in 0 until n) {
                            if (anyPeer.send(to, payload) ===
                                DatagramSend.Sent
                            ) {
                                sent++
                            }
                        }
                    }
                val oneBytes = AllocationWindows.smallestOf { for (i in 0 until n) if (onePeer.send(payload) === DatagramSend.Sent) sent++ }
                println("[send allocation] any-peer=$anyBytes B over $n sends, one-peer=$oneBytes B over $n sends, sent=$sent")
                assertTrue(sent > 0, "no send was taken at all")
                assertEquals(0L, anyBytes, "any-peer sends must not allocate (any-peer=$anyBytes B over $n sends)")
                assertEquals(0L, oneBytes, "one-peer sends must not allocate (one-peer=$oneBytes B over $n sends)")
            } finally {
                onePeer.close()
                anyPeer.close()
                receiver.close()
            }
        }
}
