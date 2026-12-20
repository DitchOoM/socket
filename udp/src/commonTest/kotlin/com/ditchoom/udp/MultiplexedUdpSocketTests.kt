@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.udp

import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceiveResult
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.testkit.udp.CopiedDatagram
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.lendAndFree
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The RFC 9443 port-sharing arrangement, over an in-memory channel: QUIC and the ICE/media protocols
 * on ONE socket, each reaching its own stack.
 *
 * Every test here runs with no socket, no port and no wall-clock — [demultiplex] is defined over any
 * [AnyPeerDatagramChannel], which is precisely so a consumer (a sans-I/O media stack, say) can test
 * its half of a shared port the same way, driving datagrams in by hand.
 */
class MultiplexedUdpSocketTests {
    private val local = SocketAddress(IpAddress("192.0.2.1"), Port(443))
    private val peer = SocketAddress(IpAddress("192.0.2.20"), Port(51234))
    private val relay = SocketAddress(IpAddress("192.0.2.10"), Port(3478))

    /** A recorded send, so a test can assert which branch reached the wire and where it went. */
    private class SentDatagram(
        val firstByte: Byte,
        val to: SocketAddress,
    )

    /**
     * An in-memory [AnyPeerDatagramChannel]: [deliver] plays a datagram in as if the kernel had, and
     * [sent] records what went out. This is the whole test harness a shared-port consumer needs.
     */
    private class FakeChannel(
        override val localAddress: SocketAddress,
    ) : AnyPeerDatagramChannel {
        private val inbound = Channel<CopiedDatagram>(Channel.UNLIMITED)
        val sent = mutableListOf<SentDatagram>()
        private var open = true

        override val isOpen: Boolean get() = open
        override val capabilities: DatagramCapabilities = DatagramCapabilities.None
        override val maxPayload: ByteCount = MAX_UDP_DATAGRAM_SIZE
        override val delivery: DatagramDelivery = DatagramDelivery.Raw

        /** Every payload [deliver] made, so a test can ask which were given back. */
        val delivered = mutableListOf<FreeProbe>()

        fun deliver(
            firstByte: Byte,
            from: SocketAddress,
            payloadSize: Int = 4,
        ) {
            val payload = FreeProbe(BufferFactory.deterministic().allocate(payloadSize.bytes))
            repeat(payloadSize) { i -> payload.writeByte(if (i == 0) firstByte else i.toByte()) }
            payload.resetForRead()
            delivered += payload
            inbound.trySend(CopiedDatagram(payload, from))
        }

        /** A zero-length datagram — legal UDP, and classifiable by nothing. */
        fun deliverEmpty(from: SocketAddress) {
            val payload = BufferFactory.deterministic().allocate(1.bytes)
            payload.resetForRead()
            payload.setLimit(0)
            inbound.trySend(CopiedDatagram(payload, from))
        }

        private val lender = DatagramLender()

        override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
            val took = inbound.receiveCatching()
            return if (took.isSuccess) lender.lendAndFree(took.getOrThrow(), handler) else DatagramReceiveResult.Closed()
        }

        override fun send(
            to: SocketAddress,
            payload: ReadBuffer,
            options: DatagramSendOptions,
        ): DatagramSend {
            val start = payload.position()
            sent += SentDatagram(payload.readByte(), to)
            payload.position(start) // a send must not consume the caller's buffer
            return DatagramSend.Sent
        }

        override fun close() {
            open = false
            inbound.close()
        }
    }

    /** A buffer that says whether it was freed: what the shared reader allocated for a datagram is its consumer's to give back. */
    @OptIn(InternalBufferApi::class)
    private class FreeProbe(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        BufferWrapper {
        var freed = false
            private set

        override fun wrapped(): PlatformBuffer = inner

        override fun freeNativeMemory() {
            freed = true
            inner.freeNativeMemory()
        }
    }

    private fun buffer(firstByte: Byte): PlatformBuffer =
        BufferFactory.deterministic().allocate(1.bytes).apply {
            writeByte(firstByte)
            resetForRead()
        }

    /** The core split: QUIC bytes reach the QUIC branch, everything else reaches the consumer flow. */
    @Test
    fun quicAndMediaReachTheirOwnStacksFromOnePort() =
        runTest {
            val channel = FakeChannel(local)
            val mux = channel.demultiplex(backgroundScope)

            channel.deliver(0xC0.toByte(), from = peer) // QUIC Initial (long header)
            channel.deliver(0x00, from = peer) // STUN binding
            channel.deliver(22, from = peer) // DTLS handshake
            channel.deliver(0x80.toByte(), from = peer) // RTP
            channel.deliver(0x50, from = peer) // QUIC 1-RTT (short header)

            val media = mutableListOf<MultiplexedProtocol.NonQuic>()
            val collector =
                launch {
                    mux.datagrams
                        .take(3)
                        .toList()
                        .mapTo(media) { it.protocol }
                }

            val firstQuic = assertIs<CopiedReceive.Received>(mux.quic.receiveCopied())
            assertEquals(0xC0.toByte(), firstQuic.datagram.payload.readByte())
            val secondQuic = assertIs<CopiedReceive.Received>(mux.quic.receiveCopied())
            assertEquals(0x50, secondQuic.datagram.payload.readByte())

            collector.join()
            assertEquals(
                listOf(MultiplexedProtocol.Stun, MultiplexedProtocol.Dtls, MultiplexedProtocol.RtpRtcp),
                media,
                "the non-QUIC branch keeps arrival order and classifies each datagram",
            )
            assertEquals(MultiplexedDropCounts(), mux.dropped.value, "nothing was dropped")
            assertEquals(local, mux.localAddress)
            assertEquals(local, mux.quic.localAddress, "both branches report the one shared port")
        }

    /** The TURN relay set is honored end to end, not just in the pure classifier. */
    @Test
    fun turnChannelDataFromTheRelayIsNotMistakenForQuic() =
        runTest {
            val channel = FakeChannel(local)
            val mux = channel.demultiplex(backgroundScope, relays = TurnRelays(setOf(relay)))

            channel.deliver(0x40, from = relay) // ChannelData: TURN, because of who sent it
            channel.deliver(0x40, from = peer) // same byte from anyone else: a QUIC short header

            assertEquals(MultiplexedProtocol.TurnChannel, mux.datagrams.first().protocol)
            assertIs<CopiedReceive.Received>(mux.quic.receiveCopied())
        }

    /**
     * Closing the QUIC listener must not take the call down with it: the QUIC branch detaches, and the
     * port keeps serving media. This is the reason the QUIC stack gets a branch and not the socket.
     */
    @Test
    fun closingTheQuicBranchLeavesThePortServingMedia() =
        runTest {
            val channel = FakeChannel(local)
            val mux = channel.demultiplex(backgroundScope)

            mux.quic.close()
            runCurrent()

            assertIs<CopiedReceive.Closed>(mux.quic.receiveCopied(), "the QUIC stack sees a closed channel")
            assertFalse(mux.quic.isOpen)
            assertTrue(channel.isOpen, "the socket itself is untouched")

            channel.deliver(0x00, from = peer) // STUN still flows
            assertEquals(MultiplexedProtocol.Stun, mux.datagrams.first().protocol)

            channel.deliver(0xC0.toByte(), from = peer) // QUIC now has nowhere to go
            runCurrent()
            assertEquals(1, mux.dropped.value.quicOverflow, "post-detach QUIC datagrams are counted, not leaked")

            mux.send(buffer(0x01), to = peer)
            assertEquals(1, channel.sent.size, "media can still reply from the shared port")
        }

    /**
     * A datagram the QUIC branch had buffered when its stack detached has no consumer left: it is freed by the close and not
     * left in the channel for ever, which for a pooled payload is a run of the pool never returned.
     */
    @Test
    fun closingTheQuicBranchFreesWhatItHadBuffered() =
        runTest {
            val channel = FakeChannel(local)
            val mux = channel.demultiplex(backgroundScope)

            channel.deliver(0xC0.toByte(), from = peer)
            channel.deliver(0x50, from = peer)
            runCurrent() // both are in the branch's buffer, taken by nobody
            mux.quic.close()
            runCurrent()

            assertEquals(listOf(true, true), channel.delivered.map { it.freed }, "what the detached branch held was freed")
        }

    /** Closing the mux ends both branches, and what neither consumer took is freed with them. */
    @Test
    fun closingTheMuxFreesWhatNoConsumerTook() =
        runTest {
            val channel = FakeChannel(local)
            val mux = channel.demultiplex(backgroundScope)

            channel.deliver(0xC0.toByte(), from = peer)
            channel.deliver(0x00, from = peer)
            runCurrent()
            mux.close()
            runCurrent()

            assertEquals(listOf(true, true), channel.delivered.map { it.freed }, "what the closed mux held was freed")
        }

    /** Closing the mux closes the socket and ends both branches — no consumer is left suspended. */
    @Test
    fun closingTheMuxEndsBothBranches() =
        runTest {
            val channel = FakeChannel(local)
            val mux = channel.demultiplex(backgroundScope)

            mux.close()
            runCurrent()

            assertFalse(channel.isOpen)
            assertIs<CopiedReceive.Closed>(mux.quic.receiveCopied())
            assertEquals(emptyList(), mux.datagrams.toList(), "the consumer flow completes instead of hanging")
        }

    /** Both stacks send through the one socket, so replies leave from the port the peer is talking to. */
    @Test
    fun bothBranchesSendThroughTheOnePort() =
        runTest {
            val channel = FakeChannel(local)
            val mux = channel.demultiplex(backgroundScope)

            mux.quic.send(peer, buffer(0xC0.toByte()))
            mux.send(buffer(0x00), to = relay)

            assertEquals(listOf<Byte>(0xC0.toByte(), 0x00), channel.sent.map { it.firstByte })
            assertEquals(listOf(peer, relay), channel.sent.map { it.to })
        }

    /** RFC 9443 says drop the unassigned range; a zero-length datagram has nothing to classify at all. */
    @Test
    fun unroutableDatagramsAreDroppedAndCounted() =
        runTest {
            val channel = FakeChannel(local)
            val mux = channel.demultiplex(backgroundScope)

            channel.deliver(0x04, from = peer) // unassigned (4..15)
            channel.deliverEmpty(from = peer)
            channel.deliver(0x00, from = peer) // a real STUN datagram behind them
            runCurrent()

            assertEquals(MultiplexedProtocol.Stun, mux.datagrams.first().protocol)
            assertEquals(2, mux.dropped.value.unroutable)
            assertEquals(0, mux.dropped.value.nonQuicOverflow)
        }

    /**
     * A consumer that stops draining must not stall the shared reader — that would turn a slow media
     * stack into a QUIC outage. The branch drops its oldest datagrams and says so.
     */
    @Test
    fun aStalledConsumerDropsOldestInsteadOfStallingTheOtherStack() =
        runTest {
            val channel = FakeChannel(local)
            val mux = channel.demultiplex(backgroundScope, branchCapacity = 2)

            repeat(5) { channel.deliver(0x00, from = peer) } // nobody is collecting the media branch
            channel.deliver(0xC0.toByte(), from = peer) // QUIC behind the pile-up
            runCurrent()

            assertEquals(3, mux.dropped.value.nonQuicOverflow, "5 delivered, 2 buffered → 3 dropped")
            assertEquals(0, mux.dropped.value.quicOverflow)
            assertIs<CopiedReceive.Received>(
                mux.quic.receiveCopied(),
                "QUIC still got its datagram while the media branch was overflowing",
            )
        }
}
