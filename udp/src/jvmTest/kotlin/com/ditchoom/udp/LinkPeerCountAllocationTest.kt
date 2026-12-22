@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    InternalQnetApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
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

    /**
     * Bytes the server thread allocated in the cheapest of the [rounds] rounds over [peers] peers after the first. What a datagram costs is
     * in every round. What is in one alone is the JVM's: it specialises the handle of a native call once, on the calling thread, after a
     * number of calls that how the datagrams came decides the round of (47 KB under `Invokers.maybeCustomize`, recorded with JFR).
     */
    private fun cheapestRound(
        engine: DatagramEngine,
        peers: Int,
        rounds: Int,
    ): Long {
        val rig = LinkRig(openOn(engine, specOf(loopback4())), slots = batch, slotBytes = 1500)
        val target = InetSocketAddress(InetAddress.getByName("127.0.0.1"), rig.local.port)
        val payload = ByteBuffer.allocate(64)
        var cheapest = Long.MAX_VALUE
        try {
            for (round in 0 until rounds) {
                var bytes = 0L
                var heard = 0
                val ports = FreePorts()
                for (first in 0 until peers step batch) {
                    val count = minOf(batch, peers - first)
                    repeat(count) {
                        ports.next().use { sender ->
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
                check(heard == peers) { "$heard datagrams of $peers" }
                if (round > 0) cheapest = minOf(cheapest, bytes)
            }
        } finally {
            rig.close()
        }
        return cheapest
    }

    private fun perPeerCount(engine: DatagramEngine): Map<Int, Long> = PEER_COUNTS.associateWith { cheapestRound(engine, it, rounds = 5) }

    @Test
    fun theJdkEnginesCostPerDatagramDoesNotGrowWithThePeerCount() {
        val bytes =
            perPeerCount(JdkDatagramEngine())
                .mapValues { (peers, round) -> round.toDouble() / peers }
        println("PEERCOUNT jdk $bytes")
        assertEquals(bytes.getValue(100), bytes.getValue(10_000), "bytes per datagram at 100 and 10,000 peers: $bytes")
        assertEquals(bytes.getValue(100), bytes.getValue(1_000), "bytes per datagram at 100 and 1,000 peers: $bytes")
    }

    @Test
    fun theQnetEngineAllocatesNothingPerDatagramAtAnyPeerCount() {
        val bytes = perPeerCount(QnetDatagramEngine(qnetCallsOfThisRuntime(), BufferFactory.deterministic()))
        println("PEERCOUNT qnet $bytes")
        for ((peers, round) in bytes) assertEquals(0L, round, "bytes of a whole round at $peers peers: $bytes")
    }

    /** One peer that keeps sending, as a client's server does: the JDK answers one address object for it, and the link makes nothing of its own. */
    @Test
    fun theJdkEngineAllocatesNothingPerDatagramOfOneSteadyPeer() {
        val hearer = LinkRig(openOn(JdkDatagramEngine(), specOf(loopback4())), slots = batch)
        val speaker = LinkRig(openOn(JdkDatagramEngine(), specOf(loopback4())), slots = batch)
        try {
            val rounds = List(ROUNDS) { steadyRound(hearer, speaker) }
            assertEquals(0L, rounds.drop(1).min(), "bytes per round of $batch datagrams: $rounds")
        } finally {
            hearer.close()
            speaker.close()
        }
    }

    private fun steadyRound(
        hearer: LinkRig,
        speaker: LinkRig,
    ): Long {
        repeat(batch) { speaker.queue(hearer.local, bytesOf(it)) }
        speaker.flush()
        var bytes = 0L
        var heard = 0
        while (heard < batch) {
            var result: ReceiveResult? = null
            bytes += AllocationWindows.bytesOf { result = hearer.link.receive(hearer.inbox) }
            when (val r = result) {
                is ReceiveResult.Got -> heard += r.count
                is ReceiveResult.Backlog -> heard += r.count
                ReceiveResult.Empty -> hearer.awaitReadable()
                else -> error("receive: $r")
            }
        }
        return bytes
    }

    /**
     * Senders on ports of their own, none twice. No system hands these ports out by itself (Linux starts at 32,768, macOS and Windows at
     * 49,152), and one that is held or reserved on this host is passed over.
     */
    private class FreePorts {
        private var port = FIRST_PORT

        fun next(): DatagramChannel {
            while (port <= LAST_PORT) {
                val sender = DatagramChannel.open()
                try {
                    return sender.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port++))
                } catch (held: SocketException) {
                    sender.close()
                }
            }
            error("no port is free from $FIRST_PORT to $LAST_PORT")
        }
    }

    private companion object {
        const val FIRST_PORT = 12_000
        const val LAST_PORT = 32_000
        const val ROUNDS = 20
        val PEER_COUNTS = intArrayOf(100, 1_000, 10_000).toList()
    }
}
