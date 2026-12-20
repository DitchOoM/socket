package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.transport.ExperimentalDatagramApi
import com.sun.management.ThreadMXBean
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The runtime witness for the send path's allocation promise: a send on a real socket allocates nothing per datagram, one-peer or
 * any-peer, and the answer is one of the shared [DatagramSend] values. Mirrors [DatagramValueClassAllocationTest]'s HotSpot
 * `ThreadMXBean` methodology: the minimum over several trials of a loop of sends, which must stay within measurement slack, nowhere
 * near the >= 16 bytes per datagram that a per-send view, answer or option object would cost.
 */
@OptIn(ExperimentalDatagramApi::class)
class DatagramSendAllocationTest {
    private val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean

    private inline fun minAllocatedBytes(
        trials: Int,
        block: () -> Unit,
    ): Long {
        val tid = Thread.currentThread().threadId()
        var min = Long.MAX_VALUE
        repeat(trials) {
            val before = bean.getThreadAllocatedBytes(tid)
            block()
            val used = bean.getThreadAllocatedBytes(tid) - before
            if (used < min) min = used
        }
        return min
    }

    @Test
    fun aSendAllocatesNothingPerDatagram() =
        runBlocking {
            if (!bean.isThreadAllocatedMemorySupported) return@runBlocking // HotSpot only; skip elsewhere.
            bean.isThreadAllocatedMemoryEnabled = true
            val receiver = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val anyPeer = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val onePeer = UdpSocket.connect(Dial("127.0.0.1", receiver.localAddress.port.number))
            try {
                val payload = BufferFactory.Default.allocate(64.bytes)
                repeat(64) { payload.writeByte(1) }
                payload.resetForRead()
                val to = receiver.localAddress
                val n = 1000
                var answers = 0L
                fun tally(answer: DatagramSend) {
                    if (answer === DatagramSend.Sent) answers++
                }
                val anyPeerLoop: () -> Unit = { for (i in 0 until n) tally(anyPeer.send(to, payload)) }
                val onePeerLoop: () -> Unit = { for (i in 0 until n) tally(onePeer.send(payload)) }
                repeat(20) {
                    anyPeerLoop()
                    onePeerLoop()
                }
                val anyBytes = minAllocatedBytes(10, anyPeerLoop)
                val oneBytes = minAllocatedBytes(10, onePeerLoop)
                println("[send allocation] any-peer=$anyBytes B over $n sends, one-peer=$oneBytes B over $n sends, sent=$answers")
                assertTrue(answers > 0, "no send was taken at all")
                assertTrue(anyBytes < 1024, "any-peer sends must not allocate (any-peer=$anyBytes B over $n sends)")
                assertTrue(oneBytes < 1024, "one-peer sends must not allocate (one-peer=$oneBytes B over $n sends)")
            } finally {
                onePeer.close()
                anyPeer.close()
                receiver.close()
            }
        }
}
