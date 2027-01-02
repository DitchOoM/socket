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
import com.ditchoom.transport.datagram.close
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.QnetCalls
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A server link hears from many peers, one datagram each in turn: what its receive path allocates per datagram must not depend on
 * how many peers there are. Real loopback sockets; each peer is a socket bound to its own port, opened for its one datagram.
 */
class LinkPeerCountAllocationTest {
    private val batch = 50

    /** The way from a peer to the link, and the link's wait: the system's own, or one that loses what a test wants lost. */
    private interface Wire {
        fun send(
            sender: DatagramChannel,
            payload: ByteBuffer,
            to: InetSocketAddress,
        )

        /** Waits for the link to have something to read: whether it has. */
        fun comes(rig: LinkRig): Boolean
    }

    private object Loopback : Wire {
        override fun send(
            sender: DatagramChannel,
            payload: ByteBuffer,
            to: InetSocketAddress,
        ) {
            sender.send(payload, to)
        }

        override fun comes(rig: LinkRig): Boolean =
            try {
                rig.awaitReadable()
                true
            } catch (_: AssertionError) {
                false
            }
    }

    /** How many datagrams the system handed the engine since its link was opened, for an engine that can be asked. */
    private sealed interface HandedOver {
        data object Unknown : HandedOver

        class Counted(
            val datagrams: () -> Long,
        ) : HandedOver
    }

    /**
     * Bytes the server thread allocated in the cheapest of the [rounds] rounds over [peers] peers after the first. What a datagram costs is
     * in every round. What is in one alone is the JVM's: it specialises the handle of a native call once, on the calling thread, after a
     * number of calls that how the datagrams came decides the round of (47 KB under `Invokers.maybeCustomize`, recorded with JFR).
     *
     * The system may lose datagrams on loopback too, a whole batch at a time (macOS does, with bare sockets as well). A round that lost any
     * says nothing about a datagram's cost and is left out; one whole round is needed. A datagram the engine read and the link did not
     * deliver is the link's loss, and fails.
     */
    private fun cheapestRound(
        engine: DatagramEngine,
        peers: Int,
        rounds: Int,
        handedOver: HandedOver,
        wire: Wire = Loopback,
    ): Long {
        val rig = LinkRig(openOn(engine, specOf(loopback4())), slots = batch, slotBytes = 1500)
        val target = InetSocketAddress(InetAddress.getByName("127.0.0.1"), rig.local.port)
        val payload = ByteBuffer.allocate(64)
        val kept = mutableListOf<AllocationWindows.Round>()
        val lost = mutableListOf<String>()
        var sent = 0L
        var delivered = 0L
        try {
            for (round in 0 until rounds) {
                var heard = 0
                val ports = FreePorts()
                val lostBefore = lost.size
                val measured =
                    AllocationWindows.roundOn {
                        for (first in 0 until peers step batch) {
                            if (lost.size > lostBefore) break
                            val count = minOf(batch, peers - first)
                            repeat(count) {
                                ports.next().use { sender ->
                                    payload.clear()
                                    wire.send(sender, payload, target)
                                }
                            }
                            sent += count
                            var got = 0
                            while (got < count) {
                                var result: ReceiveResult? = null
                                it.measure { result = rig.link.receive(rig.inbox) }
                                when (val r = result) {
                                    is ReceiveResult.Got -> got += r.count
                                    is ReceiveResult.Backlog -> got += r.count
                                    ReceiveResult.Empty ->
                                        if (!wire.comes(rig)) {
                                            lost += "round $round: $got of $count from peer $first on. ${socketNow(rig.local.port)}"
                                            break
                                        }
                                    else -> error("receive: $r")
                                }
                                it.measure { rig.inbox.release() }
                            }
                            heard += got
                            delivered += got
                        }
                    }
                when (handedOver) {
                    HandedOver.Unknown -> Unit
                    is HandedOver.Counted ->
                        assertEquals(
                            handedOver.datagrams(),
                            delivered,
                            "of $sent sent, read by the engine and delivered",
                        )
                }
                if (lost.size > lostBefore) continue
                check(heard == peers) { "$heard datagrams of $peers" }
                if (round > 0) kept += measured
            }
        } finally {
            rig.close()
        }
        assertTrue(kept.isNotEmpty(), "no round after the first came whole: $lost")
        if (lost.isNotEmpty()) println("PEERCOUNT left out, lost on the way: $lost")
        return AllocationWindows.smallest(kept)
    }

    /** The kernel's own row of the socket on [port], with what waits in it and what it dropped; Linux alone has one. */
    private fun socketNow(port: Int): String {
        val table = File("/proc/net/udp").takeIf { it.canRead() } ?: return "This system lists no sockets."
        return table.useLines { lines -> lines.filter { ":%04X ".format(port) in it }.joinToString(prefix = "Its row: ") { it.trim() } }
    }

    private fun perPeerCount(
        engine: DatagramEngine,
        handedOver: HandedOver = HandedOver.Unknown,
    ): Map<Int, Long> = PEER_COUNTS.associateWith { cheapestRound(engine, it, rounds = 5, handedOver) }

    /** [calls], counting the datagrams the kernel handed over since the last link was opened. */
    private class CountedReads(
        private val calls: QnetCalls,
    ) : QnetCalls by calls {
        var datagrams = 0L
            private set

        override fun udpOpenSocket(spec: Long): Int {
            datagrams = 0L
            return calls.udpOpenSocket(spec)
        }

        override fun udpRecv(
            fd: Int,
            mode: Int,
            records: Long,
            count: Int,
            size: Int,
        ): Long = calls.udpRecv(fd, mode, records, count, size).also { datagrams += it and 0xffffffffL }

        override fun udpRecvCoalesced(
            fd: Int,
            records: Long,
            count: Int,
            size: Int,
        ): Long = calls.udpRecvCoalesced(fd, records, count, size).also { datagrams += it and 0xffffffffL }
    }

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
        val reads = CountedReads(qnetCallsOfThisRuntime())
        val bytes = perPeerCount(QnetDatagramEngine(reads, BufferFactory.deterministic()), HandedOver.Counted { reads.datagrams })
        println("PEERCOUNT qnet $bytes")
        for ((peers, round) in bytes) assertEquals(0L, round, "bytes of a whole round at $peers peers: $bytes")
    }

    /** Loses every datagram of the batches [whose] names, counted from 0 over all rounds, and knows it at once. */
    private inner class Losing(
        private val whose: (Int) -> Boolean,
    ) : Wire {
        private var sends = 0

        override fun send(
            sender: DatagramChannel,
            payload: ByteBuffer,
            to: InetSocketAddress,
        ) {
            if (!whose(sends++ / batch)) Loopback.send(sender, payload, to)
        }

        override fun comes(rig: LinkRig): Boolean = !whose((sends - 1) / batch) && Loopback.comes(rig)
    }

    @Test
    fun aRoundTheSystemLosesABatchOfIsLeftOut() {
        val reads = CountedReads(qnetCallsOfThisRuntime())
        val engine = QnetDatagramEngine(reads, BufferFactory.deterministic())
        // Batches 0 and 1 are the first round, 2 is lost and ends the second, 3 and 4 are the third.
        assertEquals(0L, cheapestRound(engine, peers = 100, rounds = 5, HandedOver.Counted { reads.datagrams }, Losing { it == 2 }))
    }

    @Test
    fun withoutAWholeRoundNothingIsJudged() {
        val lost =
            assertFailsWith<AssertionError> {
                cheapestRound(
                    JdkDatagramEngine(),
                    100,
                    rounds = 3,
                    HandedOver.Unknown,
                    Losing {
                        it >=
                            2
                    },
                )
            }
        assertTrue("no round after the first came whole" in lost.message.orEmpty(), "$lost")
    }

    @Test
    fun aDatagramReadAndNotDeliveredIsTheLinksLoss() {
        val reads = CountedReads(qnetCallsOfThisRuntime())
        val engine = QnetDatagramEngine(reads, BufferFactory.deterministic())
        val lost =
            assertFailsWith<AssertionError> {
                cheapestRound(engine, 100, rounds = 5, HandedOver.Counted { reads.datagrams + 1 }, Losing { it == 2 })
            }
        assertTrue("read by the engine and delivered" in lost.message.orEmpty(), "$lost")
    }

    /** One peer that keeps sending, as a client's server does: the JDK answers one address object for it, and the link makes nothing of its own. */
    @Test
    fun theJdkEngineAllocatesNothingPerDatagramOfOneSteadyPeer() {
        val hearer = LinkRig(openOn(JdkDatagramEngine(), specOf(loopback4())), slots = batch)
        val speaker = LinkRig(openOn(JdkDatagramEngine(), specOf(loopback4())), slots = batch)
        try {
            val rounds = List(ROUNDS) { steadyRound(hearer, speaker) }
            assertEquals(
                0L,
                AllocationWindows.smallest(rounds.drop(1)),
                "bytes per round of $batch datagrams: ${AllocationWindows.all(rounds)}",
            )
        } finally {
            hearer.close()
            speaker.close()
        }
    }

    private fun steadyRound(
        hearer: LinkRig,
        speaker: LinkRig,
    ): AllocationWindows.Round {
        repeat(batch) { speaker.queue(hearer.local, bytesOf(it)) }
        speaker.flush()
        var heard = 0
        return AllocationWindows.roundOn { round ->
            while (heard < batch) {
                var result: ReceiveResult? = null
                round.measure { result = hearer.link.receive(hearer.inbox) }
                when (val r = result) {
                    is ReceiveResult.Got -> heard += r.count
                    is ReceiveResult.Backlog -> heard += r.count
                    ReceiveResult.Empty -> hearer.awaitReadable()
                    else -> error("receive: $r")
                }
            }
        }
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
