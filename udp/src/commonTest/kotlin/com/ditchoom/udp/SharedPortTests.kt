@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.udp

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.testkit.udp.CopiedDatagram
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.Rfc9443Claims
import com.ditchoom.testkit.udp.lendAndFree
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The RFC 9443 port-sharing arrangement, over an in-memory channel: QUIC and the ICE/media protocols on ONE socket, each
 * reaching its own handle.
 *
 * Every test here runs with no socket, no port and no wall-clock: [share] is defined over any [AnyPeerDatagramChannel], so a
 * consumer can test its half of a shared port the same way, driving datagrams in by hand. QUIC's own claim lives in
 * `:quic-quiche`; the claim below has its bytes and its refinement, written out the same way.
 */
class SharedPortTests {
    private val local = SocketAddress(IpAddress("192.0.2.1"), Port(443))
    private val peer = SocketAddress(IpAddress("192.0.2.20"), Port(51234))
    private val relay = SocketAddress(IpAddress("192.0.2.10"), Port(3478))

    private val quicBytes = (FirstBytes.of(64, 127) as FirstBytes.Made.Ok).bytes + (FirstBytes.of(192, 255) as FirstBytes.Made.Ok).bytes

    /** QUIC on a port that never relays: 64..127 and 192..255 from anyone. */
    private val quic = ChannelClaim("QUIC", quicBytes)

    /** QUIC beside TURN: 64..79 only from senders that are not relays. */
    private fun quicBesideTurn(relays: Set<SocketAddress>) =
        ChannelClaim(
            "QUIC",
            listOf(
                Cover((FirstBytes.of(80, 127) as FirstBytes.Made.Ok).bytes + (FirstBytes.of(192, 255) as FirstBytes.Made.Ok).bytes),
                Cover((FirstBytes.of(64, 79) as FirstBytes.Made.Ok).bytes, ClaimSources.AnyExcept(relays)),
            ),
        )

    /** A recorded send, so a test can assert which handle reached the wire and where it went. */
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

        /** Runs inside every send, with the socket in use: how a test makes another handle's send find it busy. */
        var duringSend: () -> Unit = {}

        /** How many datagrams the port's reader took from this channel. */
        var consumed = 0
            private set

        override val isOpen: Boolean get() = open
        override val capabilities: DatagramCapabilities = DatagramCapabilities.None
        override val maxPayload: ByteCount = MAX_UDP_DATAGRAM_SIZE
        override val delivery: DatagramDelivery = DatagramDelivery.Raw

        fun deliver(
            firstByte: Byte,
            from: SocketAddress,
            payloadSize: Int = 4,
        ) {
            val payload = BufferFactory.deterministic().allocate(payloadSize.bytes)
            repeat(payloadSize) { i -> payload.writeByte(if (i == 0) firstByte else i.toByte()) }
            payload.resetForRead()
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

        override val inARow = InlineRun()

        override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
            val took = inbound.receiveCatching()
            if (took.isSuccess) consumed++
            return if (took.isSuccess) lender.lendAndFree(took.getOrThrow(), handler) else DatagramReceipt.Closed(end)
        }

        override fun send(
            to: SocketAddress,
            payload: ReadBuffer,
            options: DatagramSendOptions,
        ): DatagramSend {
            duringSend()
            val start = payload.position()
            sent += SentDatagram(payload.readByte(), to)
            payload.position(start) // a send must not consume the caller's buffer
            return DatagramSend.Sent
        }

        /** How the socket ends; a test makes it the system's doing. */
        var end: End = LinkFailures.weClosed

        override fun close() {
            open = false
            inbound.close()
        }
    }

    /** A buffer that says whether it was freed: what a port allocated for its handles is the port's to give back. */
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

    /** A factory that remembers every buffer it made, so a test can ask which were freed. */
    private class ProbingFactory(
        private val inner: BufferFactory = BufferFactory.deterministic(),
    ) : BufferFactory by inner {
        val made = mutableListOf<FreeProbe>()

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = FreeProbe(inner.allocate(size, byteOrder)).also { made += it }
    }

    private fun buffer(firstByte: Byte): PlatformBuffer =
        BufferFactory.deterministic().allocate(1.bytes).apply {
            writeByte(firstByte)
            resetForRead()
        }

    private class Handles(
        val quic: AnyPeerDatagramChannel,
        val stun: AnyPeerDatagramChannel,
    )

    private fun TestScope.shareQuicAndStun(
        channel: FakeChannel,
        limits: ShareLimits = ShareLimits.Default,
        factory: BufferFactory = BufferFactory.deterministic(),
        policy: Unclaimed = Unclaimed.Drop,
    ): SharedPort<Handles> =
        channel
            .share(backgroundScope, limits, factory) {
                val q = claim(quic)
                val s = claim(Rfc9443Claims.Stun)
                unclaimed(policy)
                Handles(q, s)
            }.getOrElse { throw AssertionError("refused: $it") }

    /** The core split: QUIC bytes reach QUIC's handle, STUN reaches STUN's, and what no claim covers is dropped. */
    @Test
    fun quicAndStunReachTheirOwnHandlesFromOnePort() =
        runTest {
            val channel = FakeChannel(local)
            val shared = shareQuicAndStun(channel)
            val quicHandle = shared.handles.quic
            val stunHandle = shared.handles.stun

            channel.deliver(0xC0.toByte(), from = peer) // QUIC Initial (long header)
            channel.deliver(0x00, from = peer) // STUN binding
            channel.deliver(0x50, from = peer) // QUIC 1-RTT (short header)
            channel.deliver(22, from = peer) // DTLS: nobody claimed it here

            val firstQuic = assertIs<CopiedReceive.Received>(quicHandle.receiveCopied())
            assertEquals(0xC0.toByte(), firstQuic.datagram.payload.readByte())
            val secondQuic = assertIs<CopiedReceive.Received>(quicHandle.receiveCopied())
            assertEquals(0x50, secondQuic.datagram.payload.readByte(), "a handle keeps arrival order")
            val stun = assertIs<CopiedReceive.Received>(stunHandle.receiveCopied())
            assertEquals(0x00, stun.datagram.payload.readByte())
            assertEquals(peer, stun.datagram.peer, "a datagram names its sender")
            assertEquals(1, shared.dropped().unclaimed, "the DTLS datagram had no claim")
            assertEquals(local, shared.localAddress)
            assertEquals(local, quicHandle.localAddress, "every handle reports the one shared port")
        }

    /**
     * RFC 9443 §3, every first byte: with STUN, ZRTP, DTLS, TURN ChannelData, RTP/RTCP and QUIC all claimed on one port, each of
     * the 256 first bytes reaches its table owner, 4..15 reaches nobody, and 64..79 follows the sender (a relay's is TURN's).
     */
    @Test
    fun theRfc9443TableHoldsForEveryFirstByte() =
        runTest {
            val channel = FakeChannel(local)
            val limits = (ShareLimits.Default.withInboxSlots(300) as ShareLimits.Made.Ok).limits
            val received = mutableMapOf<String, MutableList<Pair<Int, SocketAddress>>>()
            val shared =
                channel
                    .share(backgroundScope, limits, BufferFactory.deterministic()) {
                        val handles =
                            listOf(
                                claim(Rfc9443Claims.Stun),
                                claim(Rfc9443Claims.Zrtp),
                                claim(Rfc9443Claims.Dtls),
                                claim(Rfc9443Claims.turnChannel(setOf(relay))),
                                claim(quicBesideTurn(setOf(relay))),
                                claim(Rfc9443Claims.RtpRtcp),
                            )
                        unclaimed(Unclaimed.Drop)
                        handles
                    }.getOrElse { throw AssertionError("refused: $it") }
            val names = listOf("STUN", "ZRTP", "DTLS", "TURN", "QUIC", "RTP")
            shared.handles.forEachIndexed { i, handle ->
                backgroundScope.launch {
                    handle.receiveEach { datagram ->
                        received.getOrPut(names[i]) { mutableListOf() }.add((datagram.payload.readByte().toInt() and 0xFF) to datagram.peer)
                    }
                }
            }
            for (b in 0..255) {
                channel.deliver(b.toByte(), from = peer)
                if (b in 64..79) channel.deliver(b.toByte(), from = relay)
            }
            runCurrent()

            val expected = mutableMapOf<String, MutableList<Pair<Int, SocketAddress>>>()
            var unowned = 0L
            for (b in 0..255) {
                for (from in if (b in 64..79) listOf(peer, relay) else listOf(peer)) {
                    val owner =
                        when (b) {
                            in 0..3 -> "STUN"
                            in 4..15 -> ""
                            in 16..19 -> "ZRTP"
                            in 20..63 -> "DTLS"
                            in 64..79 -> if (from == relay) "TURN" else "QUIC"
                            in 80..127 -> "QUIC"
                            in 128..191 -> "RTP"
                            else -> "QUIC"
                        }
                    if (owner.isEmpty()) unowned++ else expected.getOrPut(owner) { mutableListOf() }.add(b to from)
                }
            }
            names.forEach { assertEquals(expected[it], received[it], "$it received exactly its bytes, in order") }
            assertEquals(12, unowned)
            assertEquals(unowned, shared.dropped().unclaimed, "4..15 is the one range nobody claims")
        }

    /** TURN ChannelData and a QUIC short header share 64..79; the sender settles it, end to end. */
    @Test
    fun turnChannelDataFromTheRelayIsNotMistakenForQuic() =
        runTest {
            val channel = FakeChannel(local)
            val shared =
                channel
                    .share(backgroundScope) {
                        val turn = claim(Rfc9443Claims.turnChannel(setOf(relay)))
                        val quicHandle = claim(quicBesideTurn(setOf(relay)))
                        turn to quicHandle
                    }.getOrElse { throw AssertionError("a refined pair is not an overlap: $it") }
            val (turn, quicHandle) = shared.handles

            channel.deliver(0x40, from = relay) // ChannelData: TURN, because of who sent it
            channel.deliver(0x40, from = peer) // same byte from anyone else: a QUIC short header

            assertEquals(relay, assertIs<CopiedReceive.Received>(turn.receiveCopied()).datagram.peer)
            assertEquals(peer, assertIs<CopiedReceive.Received>(quicHandle.receiveCopied()).datagram.peer)
        }

    // ---- the check at open ----

    @Test
    fun twoClaimsOverOneByteFromOneSenderFailBeforeAnyDatagramIsRead() =
        runTest {
            val channel = FakeChannel(local)
            val factory = ProbingFactory()
            channel.deliver(0x00, from = peer)
            val refused =
                channel.share(backgroundScope, bufferFactory = factory) {
                    claim(quic)
                    // TURN's 64..79 from the relay against plain QUIC's 64..79 from anyone: the relay is in both.
                    claim(Rfc9443Claims.turnChannel(setOf(relay)))
                }
            val rejected = assertIs<ClaimsOverlap>(failureOf(refused))
            assertEquals("QUIC", rejected.first)
            assertEquals("TURN ChannelData", rejected.second)
            assertEquals((FirstBytes.of(64, 79) as FirstBytes.Made.Ok).bytes, rejected.bytes)
            runCurrent()
            assertEquals(0, channel.consumed, "nothing was read: the check ran at open")
            assertTrue(factory.made.isNotEmpty() && factory.made.all { it.freed }, "what the refused claims allocated was freed")
        }

    @Test
    fun theSameClaimMadeTwiceOverlapsItself() =
        runTest {
            val refused =
                FakeChannel(local).share(backgroundScope) {
                    claim(Rfc9443Claims.Stun)
                    claim(Rfc9443Claims.Stun)
                }
            assertIs<ClaimsOverlap>(failureOf(refused))
        }

    @Test
    fun disjointClaimsAndRefinedClaimsPassTheCheck() =
        runTest {
            val refined =
                FakeChannel(local).share(backgroundScope) {
                    claim(quicBesideTurn(setOf(relay)))
                    claim(Rfc9443Claims.turnChannel(setOf(relay)))
                    claim(Rfc9443Claims.Stun)
                }
            assertIs<SharedPort<*>>(refined.getOrElse { throw AssertionError("refused: $it") })
            // Two relay sets that leave a sender in both are still an overlap: the refinement must cover the same senders.
            val differing =
                FakeChannel(local).share(backgroundScope) {
                    claim(quicBesideTurn(setOf(relay)))
                    claim(Rfc9443Claims.turnChannel(setOf(relay, peer)))
                }
            assertIs<ClaimsOverlap>(failureOf(differing))
        }

    @Test
    fun aClaimOverNothingIsRefused() =
        runTest {
            val refused = FakeChannel(local).share(backgroundScope) { claim(ChannelClaim("nothing", FirstBytes.None)) }
            assertEquals("nothing", assertIs<ClaimIsEmpty>(failureOf(refused)).name)
        }

    // ---- what no claim covers ----

    @Test
    fun unclaimedDropDropsAndCountsAndUnclaimedDeliverHandsItToTheHandler() =
        runTest {
            val dropping = FakeChannel(local)
            val droppedPort = shareQuicAndStun(dropping)
            dropping.deliver(0x04, from = peer) // unassigned (4..15)
            dropping.deliver(22, from = peer) // DTLS, unclaimed here
            runCurrent()
            assertEquals(2, droppedPort.dropped().unclaimed)

            val delivering = FakeChannel(local)
            val seen = mutableListOf<Pair<Int, SocketAddress>>()
            val deliveredPort =
                shareQuicAndStun(
                    delivering,
                    policy = Unclaimed.Deliver { seen += (it.payload.readByte().toInt() and 0xFF) to it.peer },
                )
            delivering.deliver(0x04, from = peer)
            delivering.deliver(22, from = relay)
            delivering.deliver(0x00, from = peer) // claimed: not the handler's
            runCurrent()
            assertEquals(listOf(4 to peer, 22 to relay), seen, "the handler saw the unclaimed, lent, in order")
            assertEquals(0, deliveredPort.dropped().unclaimed, "delivered is not dropped")
        }

    @Test
    fun emptyAndOversizeDatagramsAreCountedNotRouted() =
        runTest {
            val channel = FakeChannel(local)
            val shared = shareQuicAndStun(channel, (ShareLimits.Default.withSlotBytes(16.bytes) as ShareLimits.Made.Ok).limits)
            channel.deliverEmpty(from = peer)
            channel.deliver(0x00, from = peer, payloadSize = 17)
            channel.deliver(0x00, from = peer, payloadSize = 16)
            runCurrent()
            assertEquals(1, shared.dropped().empty)
            assertEquals(1, shared.dropped().oversize)
            assertIs<CopiedReceive.Received>(shared.handles.stun.receiveCopied(), "a datagram of exactly a slot is taken")
        }

    // ---- lifetimes ----

    /** Closing QUIC's handle must not take the call down with it: it detaches, and the port keeps serving the others. */
    @Test
    fun closingOneHandleLeavesThePortServingTheOthers() =
        runTest {
            val channel = FakeChannel(local)
            val shared = shareQuicAndStun(channel)

            shared.handles.quic.close()
            runCurrent()

            assertIs<CopiedReceive.Closed>(shared.handles.quic.receiveCopied(), "the detached stack sees a closed channel")
            assertFalse(shared.handles.quic.isOpen)
            assertTrue(channel.isOpen, "the socket itself is untouched")
            assertEquals(DatagramSend.Dropped.Closed, shared.handles.quic.send(peer, buffer(0x01)), "a detached handle sends nothing")

            channel.deliver(0x00, from = peer) // STUN still flows
            assertIs<CopiedReceive.Received>(shared.handles.stun.receiveCopied())
            channel.deliver(0xC0.toByte(), from = peer) // QUIC has nowhere to go
            runCurrent()
            assertEquals(1, shared.dropped().byClaim["QUIC"], "post-detach datagrams are counted, not leaked")
            assertEquals(DatagramSend.Sent, shared.handles.stun.send(peer, buffer(0x01)), "the others can still reply from the shared port")
            assertEquals(1, channel.sent.size)
        }

    @Test
    fun closingThePortEndsEveryHandleAndFreesItsMemory() =
        runTest {
            val channel = FakeChannel(local)
            val factory = ProbingFactory()
            val shared = shareQuicAndStun(channel, factory = factory)
            val parked = launch { shared.handles.stun.receiveEach { } }
            runCurrent()
            channel.deliver(0xC0.toByte(), from = peer)
            runCurrent()

            shared.close()
            runCurrent()

            assertFalse(channel.isOpen)
            assertTrue(parked.isCompleted, "the receiver parked on a handle was woken and told it ended")
            assertIs<CopiedReceive.Closed>(shared.handles.quic.receiveCopied())
            assertTrue(factory.made.isNotEmpty() && factory.made.all { it.freed }, "every slot of every handle was freed")
            assertEquals(DatagramSend.Dropped.Closed, shared.handles.stun.send(peer, buffer(0x01)))
        }

    /** A socket the system took back says so on every handle, as it does on a channel nobody shares; a handle closed before was closed by us. */
    @Test
    fun everyHandleAnswersTheEndTheSocketHad() =
        runTest {
            val channel = FakeChannel(local)
            val shared = shareQuicAndStun(channel)
            val parked = async { shared.handles.stun.receiveEach { } }
            shared.handles.quic.close()
            runCurrent()

            channel.end = LinkFailures.takenByOs
            channel.close()
            runCurrent()

            assertSame(LinkFailures.takenByOs, parked.await().end)
            assertSame(LinkFailures.takenByOs, assertIs<CopiedReceive.Closed>(shared.handles.stun.receiveCopied()).end)
            assertIs<End.WeClosed>(assertIs<CopiedReceive.Closed>(shared.handles.quic.receiveCopied()).end)
        }

    // ---- backpressure ----

    /** A handle that stops draining must not stall the reader: that would turn one slow stack into every stack's outage. */
    @Test
    fun aStalledHandleDropsWhatArrivesAndNeverStallsTheOthers() =
        runTest {
            val channel = FakeChannel(local)
            val shared = shareQuicAndStun(channel, (ShareLimits.Default.withInboxSlots(2) as ShareLimits.Made.Ok).limits)

            repeat(5) { i -> channel.deliver(0x00, from = peer, payloadSize = 4 + i) } // nobody drains STUN
            channel.deliver(0xC0.toByte(), from = peer) // QUIC behind the pile-up
            runCurrent()

            assertEquals(3, shared.dropped().byClaim["STUN"], "5 delivered, 2 held: 3 dropped, counted against STUN")
            assertEquals(0, shared.dropped().byClaim["QUIC"])
            assertIs<CopiedReceive.Received>(shared.handles.quic.receiveCopied(), "QUIC still got its datagram")
            val first = assertIs<CopiedReceive.Received>(shared.handles.stun.receiveCopied())
            assertEquals(
                4,
                first.datagram.payload.remaining(),
                "the one that arrives at a full ring is the one dropped: the oldest is held",
            )
        }

    // ---- sends ----

    @Test
    fun everyHandleSendsThroughTheOnePort() =
        runTest {
            val channel = FakeChannel(local)
            val shared = shareQuicAndStun(channel)

            assertEquals(DatagramSend.Sent, shared.handles.quic.send(peer, buffer(0xC0.toByte())))
            assertEquals(DatagramSend.Sent, shared.handles.stun.send(relay, buffer(0x00)))

            assertEquals(listOf<Byte>(0xC0.toByte(), 0x00), channel.sent.map { it.firstByte })
            assertEquals(listOf(peer, relay), channel.sent.map { it.to })
        }

    /**
     * A send that finds the socket in another handle's send is taken and goes out right after it, in order, and answers Sent: not a
     * Full the socket never said.
     */
    @Test
    fun aSendThatFindsTheSocketBusyIsQueuedAndGoesOutInOrder() =
        runTest {
            val channel = FakeChannel(local)
            val shared = shareQuicAndStun(channel)
            val answers = mutableListOf<DatagramSend>()
            channel.duringSend = {
                channel.duringSend = {}
                // The socket is in QUIC's send: STUN sends twice meanwhile, then QUIC sends again.
                answers += shared.handles.stun.send(relay, buffer(0x01))
                answers += shared.handles.stun.send(relay, buffer(0x02))
                answers += shared.handles.quic.send(peer, buffer(0xC2.toByte()))
            }

            assertEquals(DatagramSend.Sent, shared.handles.quic.send(peer, buffer(0xC1.toByte())))

            assertEquals<List<DatagramSend>>(List(3) { DatagramSend.Sent }, answers, "taken, though the socket was busy")
            assertEquals(
                listOf<Byte>(0xC1.toByte(), 0xC2.toByte(), 0x01, 0x02),
                channel.sent.map { it.firstByte },
                "the sender's own datagram first, then each handle's queue in claim order, each in its own order",
            )
        }

    @Test
    fun aSendThatFindsTheSocketBusyAndNoRoomInItsOutboxAnswersFull() =
        runTest {
            val channel = FakeChannel(local)
            val shared = shareQuicAndStun(channel, (ShareLimits.Default.withOutboxSlots(1) as ShareLimits.Made.Ok).limits)
            val answers = mutableListOf<DatagramSend>()
            channel.duringSend = {
                channel.duringSend = {}
                answers += shared.handles.stun.send(relay, buffer(0x01))
                answers += shared.handles.stun.send(relay, buffer(0x02))
            }
            shared.handles.quic.send(peer, buffer(0xC1.toByte()))
            assertEquals(listOf(DatagramSend.Sent, DatagramSend.Dropped.Full), answers, "the second finds the one-slot outbox taken")
        }

    private fun failureOf(outcome: com.ditchoom.outcome.Outcome<*, *>): com.ditchoom.outcome.Failure =
        outcome.fold<com.ditchoom.outcome.Failure>({ throw AssertionError("expected a refusal, got $it") }, { it })
}
