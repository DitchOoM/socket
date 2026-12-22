@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, InternalQnetApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A server link hears from many peers, one datagram each in turn: what its receive path allocates per datagram must not depend on
 * how many peers there are. Real loopback sockets; each peer is a socket bound to its own port, opened for its one datagram.
 */
class LinkPeerCountAllocationTest {
    private val batch = 50

    /** Bytes the server thread allocated per datagram on the last of [rounds] rounds over [peers] peers,. */
    private fun perDatagram(
        engine: DatagramEngine,
        peers: Int,
        rounds: Int,
    ): Long {
        val rig = LinkRig(openOn(engine, specOf(loopback4())), slots = batch, slotBytes = 1500)
        val target = InetSocketAddress(InetAddress.getByName("127.0.0.1"), rig.local.port)
        val payload = ByteBuffer.allocate(64)
        var last = 0L
        try {
            for (round in 0 until rounds) {
                var bytes = 0L
                var heard = 0
                for (first in 0 until peers step batch) {
                    val count = minOf(batch, peers - first)
                    for (i in 0 until count) {
                        DatagramChannel.open().use { sender ->
                            sender.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), BASE_PORT + first + i))
                            payload.clear()
                            sender.send(payload, target)
                        }
                    }
                    var got = 0
                    while (got < count) {
                        var result: ReceiveResult? = null
                        bytes += AllocationWindows.bytesOf { result = rig.link.receive(rig.inbox) }
                        when (val r = result) {
                            is ReceiveResult.Got -> got += r.count
                            is ReceiveResult.Backlog -> got += r.count
                            ReceiveResult.Empty -> rig.awaitReadable()
                            else -> error("receive: $r")
                        }
                        bytes += AllocationWindows.bytesOf { rig.inbox.release() }
                    }
                    heard += got
                }
                last = bytes / heard
            }
        } finally {
            rig.close()
        }
        return last
    }

    private fun perPeerCount(engine: DatagramEngine): Map<Int, Long> = PEER_COUNTS.associateWith { perDatagram(engine, it, rounds = 4) }

    @Test
    fun theJdkEnginesCostPerDatagramDoesNotGrowWithThePeerCount() {
        val bytes = perPeerCount(JdkDatagramEngine())
        println("PEERCOUNT jdk $bytes")
        assertEquals(bytes.getValue(100), bytes.getValue(10_000), "bytes per datagram at 100 and 10,000 peers: $bytes")
        assertEquals(bytes.getValue(100), bytes.getValue(1_000), "bytes per datagram at 100 and 1,000 peers: $bytes")
    }

    @Test
    fun theQnetEngineAllocatesNothingPerDatagramAtAnyPeerCount() {
        val bytes = perPeerCount(QnetDatagramEngine(qnetCallsOfThisRuntime(), BufferFactory.deterministic()))
        println("PEERCOUNT qnet $bytes")
        for ((peers, perDatagram) in bytes) assertEquals(0L, perDatagram, "bytes per datagram at $peers peers: $bytes")
    }

    private companion object {
        const val BASE_PORT = 30_000
        val PEER_COUNTS = intArrayOf(100, 1_000, 10_000).toList()
    }
}
