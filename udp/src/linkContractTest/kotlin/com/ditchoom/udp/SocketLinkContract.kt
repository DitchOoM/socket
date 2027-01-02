@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.address.InterfaceKind
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramSlots
import com.ditchoom.io.datagram.EarlyRefusal
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.HostOptions
import com.ditchoom.io.datagram.LinkAdded
import com.ditchoom.io.datagram.LinkBindRefused
import com.ditchoom.io.datagram.LinkFacts
import com.ditchoom.io.datagram.LinkFamilies
import com.ditchoom.io.datagram.LinkFragmentation
import com.ditchoom.io.datagram.LinkHonours
import com.ditchoom.io.datagram.LinkOpened
import com.ditchoom.io.datagram.LinkTells
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.RoomWake
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.io.datagram.SendMark
import com.ditchoom.io.datagram.SendOptions
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.Via
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.datagram.toEcn
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.testshared.onAPortNoSystemHandsOut
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.datagram.close
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What a link of any peer answers for a target no datagram can go to, before it asks the system. */
private val NOT_AN_ADDRESS = DatagramRefusal.PeerRefusal.SendFailed(DatagramRefusal.LinkRefusal.Broken.Invalid)

/** Runs [block] on a thread of its own and returns when it has finished. */
internal expect fun onAnotherThread(block: () -> Unit)

/**
 * What every engine over real sockets does, each verb of the link on loopback with no fake under it. A platform's engine is a
 * subclass that says which engine and what it differs in ([reportedMark], [assertWaits]); the tests are the same for all of them,
 * and for [BatchedPassTests]' batching settings.
 */
internal abstract class SocketLinkContract {
    protected abstract val engine: DatagramEngine

    /** What this engine reports for a datagram that was sent with [sent]: the mark itself where the engine reads it, else [Ecn.Unknown]. */
    protected abstract fun reportedMark(sent: Ecn): Ecn

    /** What the link says it waits on. */
    protected abstract fun assertWaits(link: DatagramLink)

    protected open val batching: UdpBatching = UdpBatching.OneDatagramPerCall

    private val rigs = ArrayList<LinkRig>()

    protected fun spec(
        local: PeerKey = loopback4(),
        peering: Peering = Peering.AnyPeer,
        buffers: SocketBufferSizes = SocketBufferSizes.PlatformDefault,
        binding: NetworkBinding = NetworkBinding.DefaultRoute,
        fragmentation: Fragmentation = Fragmentation.Allowed,
    ) = specOf(local, peering, buffers, binding, batching, fragmentation)

    protected fun rig(
        local: PeerKey = loopback4(),
        slots: Int = 8,
        slotBytes: Int = 1500,
        peering: Peering = Peering.AnyPeer,
        fragmentation: Fragmentation = Fragmentation.Allowed,
    ): LinkRig = LinkRig(openOn(engine, spec(local, peering, fragmentation = fragmentation)), slots, slotBytes).also { rigs += it }

    /**
     * A rig on a port no system hands out by itself ([onAPortNoSystemHandsOut]), for a test that closes the socket and binds its port again
     * (a re-open does): a port the system gave from its own range may be given to another process in between, and the bind is then refused.
     */
    protected fun rigToBindAgain(
        slots: Int = 8,
        slotBytes: Int = 1500,
    ): LinkRig =
        LinkRig(
            onAPortNoSystemHandsOut { port ->
                engine.openUnlessHeld(spec(loopback4(port)), port)
            },
            slots,
            slotBytes,
        ).also { rigs += it }

    protected inline fun tidy(block: () -> Unit) =
        try {
            block()
        } finally {
            closeAll()
        }

    protected fun closeAll() = rigs.forEach { it.close() }

    /**
     * The loop is told of a close from another thread while that close is still under way. Here it lets go inside that very call, the earliest it can:
     * the port is free as soon as it has, and not only once the closer is done too.
     */
    @Test
    fun aLinkClosedOutsideItsLoopGivesItsPortBackWhenTheLoopLetsGo() {
        val opened = openToBindAgain(engine)
        val link = opened.link as? SeatedLink ?: error("${opened.link} is watched by no poller")
        val again = ArrayList<Opened>()
        val loop =
            object : LinkSeat by LinkSeat.Nobody {
                override fun linkClosed() {
                    link.unseated()
                    again += engine.open(specOf(opened.local))
                }
            }
        assertSame(Seating.Taken, link.seated(loop))
        opened.link.close()
        assertIs<Opened.Link>(again.single(), "the port was still held").link.close()
    }

    @Test
    fun aDatagramSentOnOneLinkArrivesOnAnotherWithItsSenderAndBytes() =
        tidy {
            val a = rig()
            val b = rig()
            assertNotEquals(0, a.local.port, "the bound port is reported")
            a.queue(b.local, bytesOf(1, 2, 3, 4, 5))
            assertEquals(listOf<RecordOutcome>(RecordOutcome.Sent), a.flush())
            val got = b.receive(1)
            assertEquals(a.local, got[0].first)
            assertEquals(listOf<Byte>(1, 2, 3, 4, 5), got[0].second)
        }

    @Test
    fun theSameSenderIsTheSameKeyObjectEachTime() =
        tidy {
            val a = rig()
            val b = rig()
            repeat(3) { a.queue(b.local, bytesOf(it)) }
            a.flush()
            val keys = b.receive(3).map { it.first }
            assertSame(keys[0], keys[1])
            assertSame(keys[1], keys[2])
        }

    @Test
    fun twoLocalLinksTalkBothWaysAndEachAnswersTheOtherByTheKeyItHeard() =
        tidy {
            val a = rig()
            val b = rig()
            a.queue(b.local, bytesOf(10))
            a.flush()
            val heard = b.receive(1)[0].first
            b.queue(heard, bytesOf(20))
            b.flush()
            assertEquals(listOf<Byte>(20), a.receive(1)[0].second)
        }

    @Test
    fun aDatagramToTheSameAddressInIpv6Works() =
        tidy {
            withIpv6Loopback {
                val a = rig(loopback6())
                val b = rig(loopback6())
                assertEquals(PeerFamily.V6, a.local.family)
                a.queue(b.local, bytesOf(6, 6))
                a.flush()
                val got = b.receive(1)[0]
                assertEquals(a.local, got.first)
                assertEquals(listOf<Byte>(6, 6), got.second)
            }
        }

    @Test
    fun aSocketOfNoFamilyTakesDatagramsFromBothAddressFamilies() =
        tidy {
            val any = rig(PeerKey.Unknown)
            val four = rig()
            four.queue(PeerKey.v4(any.local.port, 0x7F000001L), bytesOf(4))
            four.flush()
            withIpv6Loopback(whenAbsent = { assertEquals(four.local, any.receive(1)[0].first) }) {
                val six = rig(loopback6())
                six.queue(PeerKey.v6(any.local.port, 0L, 1L), bytesOf(6))
                six.flush()
                val got = any.receive(2).sortedBy { it.second[0] }
                assertEquals(four.local, got[0].first, "an IPv4 sender is keyed as IPv4 on a dual-stack socket")
                assertEquals(six.local, got[1].first)
            }
        }

    /**
     * The IPv6 half of a contract. A host with an IPv6 loopback runs [body]; a host without one must refuse to open a socket
     * there, by a typed refusal, and never hand out one that cannot carry (it is IPv6 that is missing, not a skipped test).
     */
    protected inline fun withIpv6Loopback(
        whenAbsent: () -> Unit = {},
        body: () -> Unit,
    ) {
        if (hostHasIpv6Loopback()) {
            body()
        } else {
            whenAbsent()
            assertIs<Opened.Refused>(engine.open(spec(loopback6())), "a host with no IPv6 loopback opened an IPv6 loopback socket")
        }
    }

    @Test
    fun aRecordForAKeyThatNamesNoAddressIsRefusedAndTheNextOneStillGoes() =
        tidy {
            val a = rig()
            val b = rig()
            a.queue(PeerKey.Unknown, bytesOf(1))
            a.queue(b.local, bytesOf(2))
            val outcomes = a.flush()
            val refused = assertIs<RecordOutcome.Refused>(outcomes[0])
            assertEquals<Any>(NOT_AN_ADDRESS, refused.reason)
            assertSame(RecordOutcome.Sent, outcomes[1])
            assertEquals(listOf<Byte>(2), b.receive(1)[0].second)
        }

    @Test
    fun anIpv6TargetOfAnIpv4SocketIsRefusedForThatPeerAloneAndTheNextRecordStillGoes() =
        tidy {
            val a = rig()
            val b = rig()
            a.queue(loopback6(b.local.port), bytesOf(1))
            a.queue(b.local, bytesOf(2))
            val outcomes = a.flush()
            val refused = assertIs<RecordOutcome.Refused>(outcomes[0])
            assertEquals<Any>(NOT_AN_ADDRESS, refused.reason)
            assertSame(RecordOutcome.Sent, outcomes[1])
            assertEquals(listOf<Byte>(2), b.receive(1)[0].second)
        }

    /** A refused record is that record's, and the link goes on. Port 0 is an address no system sends to. */
    @Test
    fun aTargetTheSystemRefusesCostsItsOwnRecordAndEveryOtherPeerIsServed() =
        tidy {
            val a = rig(PeerKey.v4(0, 0L))
            val b = rig()
            val nowhere = loopback4(port = 0)
            for (target in listOf(nowhere, b.local, nowhere, nowhere, b.local)) a.queue(target, bytesOf(a.outbox.count))
            val outcomes = a.flush()
            for (refused in listOf(0, 2, 3)) {
                val outcome = assertIs<RecordOutcome.Refused>(outcomes[refused], "record $refused of $outcomes")
                assertEquals<Any>(NOT_AN_ADDRESS, outcome.reason)
            }
            assertEquals(listOf<Any>(RecordOutcome.Sent, RecordOutcome.Sent), listOf(outcomes[1], outcomes[4]))
            assertEquals(listOf(listOf<Byte>(1), listOf<Byte>(4)), b.receive(2).map { it.second })
        }

    @Test
    fun aMachineIsToldWhichPeerTheSystemRefusedAndKeepsItsLink() {
        val b = rig()
        val opened = openOn(engine, spec(PeerKey.Unknown))
        val nowhere = loopback4(port = 0)
        val machine = SendsOnceTo(listOf(nowhere, b.local))
        val host = DatagramHost(machine, linkTestFactory)
        try {
            assertSame(LinkAdded.Added, host.add(opened.local, opened.link))
            host.turn(Nanos(0))
            assertEquals(listOf<PeerKey>(nowhere), machine.refused)
            assertEquals(0, machine.linksLost, "the link was closed for one peer")
            assertEquals(1, b.receive(1).size)
            assertEquals(1, host.linkCount)
        } finally {
            host.close(Nanos(1))
            closeAll()
        }
    }

    @Test
    fun aDatagramOverTheUdpLimitIsRefusedAsTooLargeAndTheNextOneStillGoes() =
        tidy {
            val a = rig(slotBytes = 70_000, slots = 2)
            val b = rig()
            a.queue(b.local, ByteArray(70_000))
            a.queue(b.local, bytesOf(9))
            val outcomes = a.flush()
            val refused = assertIs<RecordOutcome.Refused>(outcomes[0])
            assertIs<DatagramRefusal.PeerRefusal.TooLarge>(refused.reason)
            assertSame(RecordOutcome.Sent, outcomes[1])
            assertEquals(listOf<Byte>(9), b.receive(1)[0].second)
        }

    /**
     * The guarantee that a dead peer is noticed is a timeout, on every engine alike. A connected link sends to a port nobody holds; the
     * machine over it ends when its own timer falls due, on the clock the test turns the host by: not before, whatever the engine's
     * socket told it meanwhile (that is only a hint, [EarlyRefusalContract]), and exactly then.
     */
    @Test
    fun aConnectedLinkToAPortNobodyHoldsEndsByTheMachinesTimeoutOnEveryEngine() {
        val dead = rig()
        val deadKey = dead.local
        dead.close()
        val opened = openOn(engine, spec(peering = Peering.OnePeer(deadKey)))
        val machine = GivesUpAfter(deadKey, DEAD_PEER_TIMEOUT_NANOS)
        val host = DatagramHost(machine, linkTestFactory)
        try {
            assertSame(LinkAdded.Added, host.add(opened.local, opened.link))
            host.turn(Nanos(0))
            assertEquals(GivesUpAfter.NEVER, machine.endedAt, "the machine sent and waits")
            host.turn(Nanos(DEAD_PEER_TIMEOUT_NANOS - 1))
            assertEquals(GivesUpAfter.NEVER, machine.endedAt, "one nanosecond before the timeout nothing has ended")
            host.turn(Nanos(DEAD_PEER_TIMEOUT_NANOS))
            assertEquals(DEAD_PEER_TIMEOUT_NANOS, machine.endedAt, "the machine ended at its timeout")
        } finally {
            host.close(Nanos(DEAD_PEER_TIMEOUT_NANOS))
        }
    }

    @Test
    fun aConnectedLinkSendsToItsPeerAndHearsOnlyFromIt() =
        tidy {
            val b = rig()
            val a = rig(peering = Peering.OnePeer(b.local))
            val stranger = rig()
            stranger.queue(a.local, bytesOf(66))
            stranger.flush()
            a.queue(PeerKey.Unknown, bytesOf(1, 2))
            a.flush()
            assertEquals(listOf<Byte>(1, 2), b.receive(1)[0].second)
            b.queue(a.local, bytesOf(3))
            b.flush()
            // The stranger's datagram was filtered by the kernel: the first one a connected link hears is its peer's.
            val got = a.receive(1)[0]
            assertEquals(b.local, got.first)
            assertEquals(listOf<Byte>(3), got.second)
        }

    /** What a connected link says of itself is held to what it does: a mark it does not tell stays unknown, and so does every other fact. */
    @Test
    fun aConnectedLinkTellsOfADatagramWhatItSaysItTells() =
        tidy {
            val b = rig()
            val a = rig(peering = Peering.OnePeer(b.local))
            a.queue(PeerKey.Unknown, bytesOf(1))
            a.flush()
            b.outbox.buffer(PeerKey.Unknown).writeByte(2)
            b.outbox.cut(b.receive(1)[0].first, SendOptions.Plain.mark(SendMark.Ect0))
            b.flush()
            while (a.link.receive(a.inbox) !is ReceiveResult.Got) a.awaitReadable()
            val tells = a.link.info[LinkFacts.Tells]
            assertSame(LinkFamilies.V4, a.link.info[LinkFacts.Families])
            assertEquals(LinkTells.Mark in tells && LinkHonours.Mark in b.link.info[LinkFacts.Honours], a.inbox.mark(0) == Ecn.Ect0)
            assertEquals(LinkTells.ArrivalAddress in tells, a.inbox.arrivedOn(0) != PeerKey.Unknown)
            assertEquals(LinkTells.ArrivalInterface in tells, a.inbox.via(0) != Via.Unknown)
            assertEquals(LinkTells.HopLimit in tells, a.inbox.hopLimit(0) != HopLimit.Unknown)
            a.inbox.release()
        }

    @Test
    fun aDatagramLargerThanASlotIsCountedAndDroppedAndOneThatJustFitsIsKept() =
        tidy {
            val a = rig(slotBytes = 400, slots = 4)
            // Capacity 1, so the datagram lands in the last slot of the block, which has no byte after it.
            val b = rig(slots = 1, slotBytes = 100)
            a.queue(b.local, ByteArray(150))
            a.queue(b.local, ByteArray(100) { 7 })
            a.queue(b.local, ByteArray(101))
            a.queue(b.local, bytesOf(5))
            a.flush()
            val kept = ArrayList<List<Byte>>()
            // Each pass takes one slot; a cut datagram counts toward the pass, so a pass of cut ones answers Backlog or Got with none.
            while (b.inbox.truncatedCount < 2L || kept.size < 2) {
                when (val result = b.link.receive(b.inbox)) {
                    is ReceiveResult.Got -> kept += slotOf(b, result.count)
                    is ReceiveResult.Backlog -> kept += slotOf(b, result.count)
                    ReceiveResult.Empty -> b.awaitReadable()
                    is ReceiveResult.Refused -> error("refused ${result.refusal}")
                    is ReceiveResult.PeerRefused -> Unit // a hint about one peer: read on
                }
            }
            assertEquals(2L, b.inbox.truncatedCount)
            assertEquals(listOf(List(100) { 7.toByte() }, listOf<Byte>(5)), kept)
        }

    /** What a link says of itself before anything was sent: a hint no system gives to a socket of any peer, and segments where it has them. */
    @Test
    fun aLinkOfAnyPeerPromisesNoHintOfAClosedPortAndSegmentsOnlyWhereItSendsThem() =
        tidy {
            val a = rig()
            assertSame(EarlyRefusal.NotGiven, a.link.info[LinkFacts.EarlyRefusal])
            assertEquals(a.link.capability.send is SendBatching.Segmented, LinkHonours.Segments in a.link.info[LinkFacts.Honours])
        }

    @Test
    fun aDatagramLargerThanASlotIsToldWithItsSender() {
        val a = rig()
        val opened = openOn(engine, spec())
        val cut = ArrayList<Pair<PeerKey, PeerKey>>()
        val machine =
            object : DatagramMachine by SendsOnceTo(emptyList()) {
                override fun onCut(
                    from: PeerKey,
                    on: PeerKey,
                    now: Nanos,
                ) {
                    cut += from to on
                }
            }
        val host = DatagramHost(machine, linkTestFactory, HostOptions.Default.withSlots(DatagramSlots.of(4, 100.bytes)))
        val waiter = waiterFor(opened.link)
        try {
            assertSame(LinkAdded.Added, host.add(opened.local, opened.link))
            a.queue(opened.local, ByteArray(101))
            a.flush()
            waiter.awaitReadable()
            host.turn(Nanos(0))
            assertEquals(listOf(a.local to opened.local), cut)
            assertEquals(1L, host.datagramsTruncated)
        } finally {
            waiter.close()
            host.close(Nanos(1))
            closeAll()
        }
    }

    /** What the link was opened as is what it says, or it says that it cannot tell. */
    @Test
    fun theLinkSaysWhetherWhatItSendsMayBeCutOnTheWay() =
        tidy {
            for ((asked, says) in listOf(
                Fragmentation.Allowed to LinkFragmentation.Allowed,
                Fragmentation.Forbidden to LinkFragmentation.Forbidden,
            )) {
                val said = rig(fragmentation = asked).link.info[LinkFacts.Fragmentation]
                if (said != LinkFragmentation.Unsaid) assertSame(says, said)
            }
        }

    private fun slotOf(
        rig: LinkRig,
        count: Int,
    ): List<List<Byte>> =
        (0 until count)
            .map { i ->
                val view = rig.inbox.view(i)
                List(view.remaining()) { view.readByte() }
            }.also { rig.inbox.release() }

    @Test
    fun aFullPassOfSeveralSlotsKeepsEveryDatagramIntactIncludingTheLast() =
        tidy {
            val a = rig()
            val b = rig(slots = 3, slotBytes = 64)
            repeat(5) { a.queue(b.local, ByteArray(10 + it) { _ -> (it + 1).toByte() }) }
            a.flush()
            val got = b.receive(5)
            assertEquals((0 until 5).map { i -> List(10 + i) { (i + 1).toByte() } }, got.map { it.second })
        }

    @Test
    fun aPassThatWrapsTheOutboxRingSendsEveryRecordInOrder() =
        tidy {
            val a = rig(slots = 8)
            val b = rig(slots = 16)
            // Six go and are consumed, so the next six take slots 6, 7, 0, 1, 2, 3: one pass whose records are not at one stride.
            repeat(6) { a.queue(b.local, bytesOf(100 + it)) }
            a.flush()
            assertEquals((100..105).map { listOf(it.toByte()) }, b.receive(6).map { it.second })
            repeat(6) { a.queue(b.local, bytesOf(it)) }
            assertEquals(List(6) { RecordOutcome.Sent }, a.flush())
            assertEquals((0..5).map { listOf(it.toByte()) }, b.receive(6).map { it.second })
        }

    @Test
    fun theLinkReportsWhereItIsBoundWhatTheSystemGrantedAndHowItWaits() =
        tidy {
            val opened = openOn(engine, spec(loopback4(), buffers = SocketBufferSizes.Sized(64_000.bytes, 128_000.bytes)))
            rigs += LinkRig(opened)
            assertNotEquals(0, opened.local.port)
            val granted = assertIs<GrantedSocketBuffers.Granted>(opened.granted)
            assertTrue(granted.send.inWholeBytes > 0 && granted.receive.inWholeBytes > 0, "granted $granted")
            assertWaits(opened.link)
            assertSame(RoomWake.Signalled, opened.link.roomWake)
            val limit = opened.link.maxPayload(PeerKey.Unknown)
            assertTrue(
                limit.fold(known = { it.inWholeBytes >= 1000 }, unknown = { false }),
                "loopback carries at least a QUIC datagram: $limit",
            )
        }

    @Test
    fun theMarkOfADatagramIsReportedAsTheEngineReadsIt() =
        tidy {
            val a = rig()
            val b = rig()
            val marks = SendMark.entries
            for (mark in marks) {
                val buffer = a.outbox.buffer(PeerKey.Unknown)
                buffer.writeByte(1)
                a.outbox.cut(b.local, SendOptions.Plain.mark(mark))
            }
            a.flush()
            val seen = b.receiveMarks(marks.size)
            assertEquals(marks.map { reportedMark(it.toEcn()) }, seen)
        }

    @Test
    fun theMarkOfAnIpv6DatagramIsReportedAsTheEngineReadsIt() =
        tidy {
            withIpv6Loopback {
                val a = rig(loopback6())
                val b = rig(loopback6())
                val marks = listOf(SendMark.Ect0, SendMark.Ect1)
                for (mark in marks) {
                    a.outbox.buffer(PeerKey.Unknown).writeByte(1)
                    a.outbox.cut(b.local, SendOptions.Plain.mark(mark))
                }
                a.flush()
                assertEquals(marks.map { reportedMark(it.toEcn()) }, b.receiveMarks(marks.size))
            }
        }

    @Test
    fun aLinkClosedFromAnotherThreadWhileTheLoopWaitsAnswersClosedAndNothingMore() =
        tidy {
            val a = rig()
            onAnotherThread {
                a.link.close()
                a.wake()
            }
            a.awaitReadableOrWoken()
            val received = a.link.receive(a.inbox)
            assertIs<ReceiveResult.Refused>(received)
            assertSame(DatagramRefusal.LinkRefusal.Closed, received.refusal)
            a.queue(a.local, bytesOf(1))
            val sent = a.link.send(a.outbox)
            assertSame(DatagramRefusal.LinkRefusal.Closed, assertIs<SendResult.Refused>(sent).refusal)
        }

    @Test
    fun aReopenedLinkKeepsItsAddressChangesItsEpochAndStillCarries() =
        tidy {
            val a = rigToBindAgain()
            val b = rig()
            val before = a.link.pathEpoch
            assertSame(Reopened.SameEndpoint, a.reopen())
            assertNotEquals(before, a.link.pathEpoch)
            assertWaits(a.link)
            a.queue(b.local, bytesOf(3))
            a.flush()
            assertEquals(a.local, b.receive(1)[0].first)
        }

    @Test
    fun aLinkClosedBeforeItsReopenSaysItIsClosedAndOpensNothing() =
        tidy {
            // No loop waits on it: the JDK keeps a closed channel's port while a selector still holds the channel.
            val opened = onAPortNoSystemHandsOut { port -> engine.openUnlessHeld(spec(loopback4(port)), port) }
            opened.link.close()
            assertSame(Reopened.LinkClosed, opened.paths.reopen())
            // Its port is free: nothing was opened on it again.
            rig(opened.local)
        }

    @Test
    fun anAddressInUseAndANetworkItCannotRideAreEachRefusedByName() =
        tidy {
            val held = rig()
            assertSame(DatagramRefusal.Address.InUse, (engine.open(spec(held.local)) as Opened.Refused).refusal)
            val pinned = engine.open(spec(loopback4(), binding = onNetwork(NetworkPin.Kind(InterfaceKind.Wifi))))
            assertSame(DatagramRefusal.Pin.Unpinnable, (pinned as Opened.Refused).refusal)
        }

    @Test
    fun theEngineTellsItsObserverWhatItOpenedAndWhatItRefused() =
        tidy {
            val recorder = Recorder(1.MiB, WhenFull.DropOldest)
            val clock =
                object : Clock {
                    override fun now(): Nanos = Nanos(1L)

                    override suspend fun sleepUntil(time: Nanos) = Unit
                }
            val watch =
                Watch.of(
                    listOf(Observation.Kept(DatagramLayer.Info, recorder)),
                    DrainStart { error("nothing is delivered live") },
                    clock,
                )
            val at = Where.Link("udp#7")
            val opened = engine.open(specOf(loopback4(), batching = batching, watch = watch, at = at)) as Opened.Link
            val taken = engine.open(specOf(opened.local, batching = batching, watch = watch, at = Where.Link("udp#8")))
            assertIs<Opened.Refused>(taken)
            opened.link.close()
            val facts = recorder.recording().of(DatagramLayer).map { it.fact }
            val told = assertIs<LinkOpened>(facts[0])
            assertEquals(opened.local, told.local)
            assertEquals(opened.granted, told.granted)
            assertEquals(opened.link.capability.send::class, told.send::class)
            assertEquals(at, told.at)
            assertEquals(Level.Info, told.level)
            val refused = assertIs<LinkBindRefused>(facts[1])
            assertSame(DatagramRefusal.Address.InUse, refused.why)
            assertEquals(Level.Warning, refused.level)
            assertEquals(2, facts.size)
            // What it tells shows the address and the sizes, nothing else of the socket.
            assertTrue(facts[0].toString().contains("127.0.0.1:${opened.local.port}"), facts[0].toString())
        }

    @Test
    fun anAddressTheHostDoesNotHaveIsRefusedAsUnavailable() =
        tidy {
            val refused = engine.open(spec(PeerKey.v4(0, 0xC0000263L)))
            assertSame(DatagramRefusal.Address.Unavailable, (refused as Opened.Refused).refusal)
        }

    @Test
    fun aLinkThatForbidsFragmentationOpensAndCarriesADatagramThePathTakes() =
        tidy {
            val a = rig(fragmentation = Fragmentation.Forbidden)
            val b = rig()
            a.queue(b.local, ByteArray(1200) { 3 })
            a.flush()
            assertEquals(1200, b.receive(1)[0].second.size)
        }
}
