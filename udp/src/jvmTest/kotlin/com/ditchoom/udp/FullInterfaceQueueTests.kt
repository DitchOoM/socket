@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalQnetApi::class,
    InternalSocketApi::class,
    ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.SendWait
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Put
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.datagram.close
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.QnetCalls
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime
import java.net.SocketAddress
import java.net.SocketException
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * The system has no buffer for a datagram: its interface's queue is full. One to a group is gone and the next goes out, which may leave by another
 * interface; one to a peer stays, and so does what is behind it.
 */
class FullInterfaceQueueTests {
    /** The system's calls, where the first datagram of the link has no buffer. */
    private class NoBufferFirst(
        private val system: QnetCalls,
    ) : QnetCalls by system {
        private var full = true

        override fun udpSend(
            fd: Int,
            family: Int,
            mode: Int,
            base: Long,
            stride: Int,
            records: Long,
            count: Int,
            segments: Int,
        ): Long {
            if (!full) return system.udpSend(fd, family, mode, base, stride, records, count, segments)
            full = false
            return Qn.ENOBUFS.toLong() shl 32
        }
    }

    private class NoBufferFirstChannel : StubDatagramChannel() {
        private var full = true

        override fun send(
            src: ByteBuffer,
            target: SocketAddress,
        ): Int {
            if (full) {
                full = false
                throw SocketException("No buffer space available")
            }
            return src.remaining().also { src.position(src.limit()) }
        }

        override fun receive(dst: ByteBuffer): SocketAddress? = null

        override fun implCloseSelectableChannel() = Unit
    }

    private val group = PeerKey.v4(9, 0xEFFF_0D47L)
    private val factory = BufferFactory.deterministic()

    private fun qnet(): DatagramLink = openOn(QnetDatagramEngine(NoBufferFirst(qnetCallsOfThisRuntime()), factory), groupSpec()).link

    private fun jdk(): DatagramLink =
        JdkDatagramLink(
            initial = NoBufferFirstChannel(),
            reopening = { it },
            connected = false,
            factory = factory,
            maxCachedPeers = 4,
            spec = groupSpec(),
            limits = InterfaceLimits { InterfaceMtus() },
            local = loopback4(1),
        )

    private fun groupSpec() = LinkSpec.of(LinkBind.Group.of(GroupStack.V4), NetworkBinding.DefaultRoute)

    /** A pass of one datagram to [first] and one to a peer: how many it took, and the first's outcome. */
    private fun DatagramLink.pass(
        outbox: DatagramOutbox,
        first: PeerKey,
    ): Pair<Int, RecordOutcome> {
        for (to in listOf(first, loopback4(9))) {
            outbox.buffer(PeerKey.Unknown).writeByte(1)
            assertEquals(Put.Taken, outbox.cut(to))
        }
        return (send(outbox) as SendResult.Took).count to outbox.outcome(0)
    }

    private fun DatagramLink.oneToAGroupIsGoneAndTheNextGoes() {
        val outbox = DatagramOutbox(this, factory, 4, 100)
        try {
            assertEquals(2 to RecordOutcome.NoBuffers, pass(outbox, group))
            assertSame(RecordOutcome.Sent, outbox.outcome(1))
            assertEquals(SendWait.Open, sendWait)
        } finally {
            outbox.free()
            close()
        }
    }

    private fun DatagramLink.oneToAPeerWaitsAndSoDoesTheNext() {
        val outbox = DatagramOutbox(this, factory, 4, 100)
        try {
            assertEquals(0 to RecordOutcome.NoBuffers, pass(outbox, loopback4(9)))
            assertEquals(SendWait.QueueFull, sendWait)
            assertEquals(2, (send(outbox) as SendResult.Took).count)
        } finally {
            outbox.free()
            close()
        }
    }

    @Test
    fun aQnetLinkGoesOnAfterAGroupsFullQueue() = qnet().oneToAGroupIsGoneAndTheNextGoes()

    @Test
    fun aJdkLinkGoesOnAfterAGroupsFullQueue() = jdk().oneToAGroupIsGoneAndTheNextGoes()

    @Test
    fun aQnetLinkWaitsForAPeersFullQueue() = qnet().oneToAPeerWaitsAndSoDoesTheNext()

    @Test
    fun aJdkLinkWaitsForAPeersFullQueue() = jdk().oneToAPeerWaitsAndSoDoesTheNext()
}
