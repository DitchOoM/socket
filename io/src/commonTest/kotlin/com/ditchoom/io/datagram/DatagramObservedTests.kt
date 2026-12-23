@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.VirtualDatagramLink
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.Pass
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private const val MS = 1_000_000L

/**
 * What a datagram link tells its observer, forced on the virtual datagram net and read back from a recorder: each fact, its level,
 * the order, and that no payload byte is in any of them. The same body runs on every platform.
 */
class DatagramObservedTests {
    private val memory = TestMemory()
    private val recorder = Recorder(1.MiB, WhenFull.DropOldest)
    private val a = PeerKey.v4(5000, 0x0A000001u)
    private val b = PeerKey.v4(3478, 0x0A000009u)

    @AfterTest
    fun giveBack() = memory.releaseAll()

    private val clock =
        object : Clock {
            var reads = 0L

            override fun now(): Nanos = Nanos(++reads)

            override suspend fun sleepUntil(time: Nanos) = Unit
        }

    private fun watch(level: com.ditchoom.sansio.Selection = DatagramLayer.Debug): Watch =
        Watch.of(listOf(Observation.Kept(level, recorder)), DrainStart { error("nothing is delivered live") }, clock)

    /** Sends [count] numbered datagrams from [a] to [b] in one flush, then nothing. */
    private class Sender(
        val from: PeerKey,
        val to: PeerKey,
        val count: Int,
    ) : DatagramMachine {
        var next = 0
        val refused = ArrayList<DatagramRefusal>()

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) = Unit

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal.PeerRefusal,
            now: Nanos,
        ) {
            refused += why
        }

        override fun onReady(
            peer: PeerKey,
            on: PeerKey,
            info: LinkInfo,
            now: Nanos,
        ) = Unit

        override fun onCut(
            from: PeerKey,
            on: PeerKey,
            now: Nanos,
        ) = Unit

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal.LinkRefusal,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            while (next < count) {
                // A recognisable payload: the facts must never carry it.
                out.buffer(from).writeLong(0x5EC2E7_5EC2E7L + next)
                if (out.cut(to) == com.ditchoom.sansio.Put.Full) break
                next++
            }
            return DatagramWake.Idle
        }
    }

    private class Sink : DatagramMachine {
        var got = 0

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) {
            got++
        }

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal.PeerRefusal,
            now: Nanos,
        ) = Unit

        override fun onReady(
            peer: PeerKey,
            on: PeerKey,
            info: LinkInfo,
            now: Nanos,
        ) = Unit

        override fun onCut(
            from: PeerKey,
            on: PeerKey,
            now: Nanos,
        ) = Unit

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal.LinkRefusal,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake = DatagramWake.Idle
    }

    /**
     * A link a test steers: its first send finds the interface queue full, its second refuses its first record for a peer and takes
     * the rest, and its batching and route can be changed from outside.
     */
    private class Steered(
        private val inner: VirtualDatagramLink,
    ) : DatagramLink by inner {
        var sends = 0
        var batching = LinkCapability(SendBatching.Multi(8), ReceiveBatching.Multi(8))
        var epoch = PathEpoch.First
        private var waiting = SendWait.Open

        override val capability: LinkCapability get() = batching
        override val pathEpoch: PathEpoch get() = epoch
        override val sendWait: SendWait get() = waiting
        override val roomWake: RoomWake = RoomWake.Signalled

        override fun send(records: SendRecords): SendResult {
            sends++
            if (sends == 1) {
                waiting = SendWait.QueueFull
                records.settle(0, RecordOutcome.NoBuffers)
                return SendResult.Took(0)
            }
            waiting = SendWait.Open
            if (sends == 2) {
                records.settle(0, RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Port))
                val rest = inner.send(OffsetBy(records, 1))
                return SendResult.Took(1 + (rest as SendResult.Took).count)
            }
            return inner.send(records)
        }
    }

    /** [records] without its first [skip] records. */
    private class OffsetBy(
        private val records: SendRecords,
        private val skip: Int,
    ) : SendRecords {
        override val count: Int get() = records.count - skip
        override val memory get() = records.memory

        override fun offset(index: Int) = records.offset(index + skip)

        override fun length(index: Int) = records.length(index + skip)

        override fun segmentSize(index: Int) = records.segmentSize(index + skip)

        override fun target(index: Int) = records.target(index + skip)

        override fun source(index: Int) = records.source(index + skip)

        override fun options(index: Int) = records.options(index + skip)

        override fun settle(
            index: Int,
            outcome: RecordOutcome,
        ) = records.settle(index + skip, outcome)
    }

    /** Interfaces with no buffer, by number: a datagram that names one is dropped, and the others go. */
    private class FullInterfaces(
        private val inner: VirtualDatagramLink,
    ) : DatagramLink by inner {
        val full = HashSet<Via>()

        override fun send(records: SendRecords): SendResult {
            for (i in 0 until records.count) {
                val outcome = if (records.options(i).via() in full) RecordOutcome.NoBuffers else RecordOutcome.Sent
                records.settle(i, outcome)
            }
            return SendResult.Took(records.count)
        }
    }

    /** Sends one datagram by each interface of [by], each turn. */
    private class ByEach(
        private val to: PeerKey,
        private val by: List<Via>,
    ) : DatagramMachine by Sink() {
        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            for (via in by) {
                out.buffer(PeerKey.Unknown).writeByte(1)
                assertEquals(Put.Taken, out.cut(to, SendOptions.Plain.via(via)))
            }
            return DatagramWake.Idle
        }
    }

    @Test
    fun aRunOfDroppedGroupDatagramsIsToldForEachInterfaceWhenItBeginsAndWhenItIsOver() {
        val vias = List(4) { Via.of(InterfaceIndex(it + 1L)) }
        val net = VirtualDatagramNet(memory, latencyNanos = 0L)
        val link = FullInterfaces(net.link(a))
        val host = DatagramHost(ByEach(b, vias), memory, HostOptions.Default.withWatch(watch(DatagramLayer.Info)))
        host.add(a, link, Where.Link("udp#1"))
        var read = 0

        /** What was told since the last look. */
        fun told(): Set<Pair<Via, String>> {
            val all =
                recorder
                    .recording()
                    .of(DatagramLayer)
                    .map { it.fact }
                    .filterIsInstance<GroupDatagramsDropped>()
                    .map { it.via to it.drops.toString() }
            val fresh = all.drop(read)
            read = all.size
            return fresh.toSet().also { assertEquals(fresh.size, it.size, "something was told twice: $fresh") }
        }

        link.full += vias.take(3)
        host.turn(Nanos(0))
        assertEquals(vias.take(3).map { it to "Began" }.toSet(), told(), "told at once")
        repeat(4) { host.turn(Nanos((1 + it) * MS)) }
        assertEquals(emptySet(), told(), "the runs go on")
        link.full -= vias[1]
        repeat(2) { host.turn(Nanos((5 + it) * MS)) }
        assertEquals(setOf(vias[1] to "Ended(5)"), told(), "only the interface that takes datagrams again")
        link.full += vias[1]
        host.turn(Nanos(7 * MS))
        assertEquals(setOf(vias[1] to "Began"), told(), "a run of its own")
        host.close(Nanos(8 * MS))
        assertEquals(setOf(vias[0] to "Ended(8)", vias[1] to "Ended(1)", vias[2] to "Ended(8)"), told(), "the link ended")
        assertEquals(22L, host.datagramsDropped)
    }

    @Test
    fun aSessionOfTheVirtualNetIsRecordedAndReadBackFactByFactWithoutAPayloadByte() {
        val net = VirtualDatagramNet(memory, latencyNanos = 0L)
        val sender = Sender(a, b, 3)
        val sink = Sink()
        val linkA = Steered(net.link(a))
        val hostA = DatagramHost(sender, memory, HostOptions.Default.withWatch(watch()))
        val hostB = DatagramHost(sink, memory, HostOptions.Default.withWatch(watch()))
        val nameA = Where.Link("udp#1")
        val nameB = Where.Link("udp#2")
        hostA.add(a, linkA, nameA)
        hostB.add(b, net.link(b), nameB)

        // Turn 1: the interface queue is full. The send waits on the timer, not on the socket.
        val wake = hostA.turn(Nanos(0))
        assertFalse(hostA.awaitingRoom)
        assertEquals(1 * MS, wake.fold({ error("a timer") }, { it.raw }))
        // Turn 2, a millisecond later: the first record is refused (its peer), the other two go. The route changes and batching steps down.
        linkA.epoch = linkA.epoch.next()
        linkA.batching = LinkCapability(SendBatching.OneByOne, ReceiveBatching.OneByOne)
        hostA.turn(Nanos(1 * MS))
        hostB.turn(Nanos(1 * MS))
        assertEquals(2, sink.got)
        hostA.close(Nanos(2 * MS))
        hostB.close(Nanos(2 * MS))

        val mine =
            recorder
                .recording()
                .of(DatagramLayer)
                .filter { it.fact.at == nameA && it.fact !is HostTurned && it.fact !is HostMembership }
                .map { it.fact }
        // The loop's hand-off points, in the order the host met them: added, a turn woken by its owner, the turn the timer ran, closed.
        val handoffs =
            recorder
                .recording()
                .of(DatagramLayer)
                .filter { it.fact.at == nameA && (it.fact is HostTurned || it.fact is HostMembership) }
                .map { it.fact }
        assertEquals(listOf("HostMembership", "HostTurned", "HostTurned", "HostMembership"), handoffs.map { it::class.simpleName })
        assertEquals(Membership.Added, assertIs<HostMembership>(handoffs[0]).change)
        assertEquals(TurnCause.Woken, assertIs<HostTurned>(handoffs[1]).cause)
        assertIs<TurnCause.TimerFired>(assertIs<HostTurned>(handoffs[2]).cause, "the second turn is the timer the first asked for")
        assertEquals(Membership.HostClosed, assertIs<HostMembership>(handoffs[3]).change)
        val kinds = mine.map { it::class.simpleName }
        assertEquals(
            listOf(
                "SendBlocked",
                "PeerRefused",
                "DatagramsSent",
                "PathEpochChanged",
                "BatchingSteppedDown",
                "SendUnblocked",
                "PeerRefused",
                "LinkEnded",
            ),
            kinds,
        )
        val blocked = assertIs<SendBlocked>(mine[0])
        assertEquals(SendWait.QueueFull, blocked.by)
        assertEquals(Level.Warning, blocked.level)
        val refused = assertIs<PeerRefused>(mine[1])
        assertEquals(DatagramRefusal.PeerRefusal.Unreachable.Port, refused.why)
        assertEquals(RefusalRun.Began, refused.run)
        assertEquals(Level.Warning, refused.level)
        val sent = assertIs<DatagramsSent>(mine[2])
        assertEquals(2, sent.count)
        assertEquals(Level.Debug, sent.level)
        assertEquals(Level.Info, mine[3].level)
        assertEquals(Level.Warning, mine[4].level)
        val unblocked = assertIs<SendUnblocked>(mine[5])
        assertEquals(SendWait.QueueFull, unblocked.by)
        assertEquals(1.milliseconds, unblocked.after)
        assertEquals(1L, assertIs<RefusalRun.Ended>(assertIs<PeerRefused>(mine[6]).run).count, "the link's end is the end of the run")
        val closed = assertIs<LinkEnded>(mine[7])
        assertEquals(Closing.ByHost, closed.closing)
        assertEquals(2L, closed.totals.datagramsOut)
        assertEquals(16L, closed.totals.bytesOut.inWholeBytes)
        assertEquals(1L, closed.totals.refused)
        assertEquals(Level.Info, closed.level)
        // Made on the host's turn: each fact says which pass, and that is told by type.
        assertTrue(mine.all { it.pass is Pass.On })

        val theirs =
            recorder
                .recording()
                .of(DatagramLayer)
                .filter { it.fact.at == nameB }
                .map { it.fact }
        val received = theirs.filterIsInstance<DatagramsReceived>().single()
        assertEquals(2, received.count)
        assertEquals(16L, received.bytes.inWholeBytes)

        // What was said is a line without the payload (0x5EC2E7...), and an address as the TCP layer shows it.
        val text = recorder.recording().of(DatagramLayer).joinToString("\n") { it.fact.toString() }
        assertFalse(text.contains("5EC2E7", ignoreCase = true) || text.contains((0x5EC2E7_5EC2E7L).toString()), text)
        assertTrue(text.contains("10.0.0.9:3478"), text)
        // Every layer at Info shows the same facts, no more than the levels say: a Debug fact is not in it.
        val atInfo = recorder.recording().of(AllLayers.Info).map { it.fact }
        assertTrue(atInfo.none { it.level == Level.Debug })
        assertTrue(atInfo.any { it is SendBlocked })
    }

    /** The network's word of a path ends no link; it is told once for each run of equal ones, with their number when the run is over. */
    @Test
    fun equalNoticesAreToldOnceAndTheirNumberWhenTheyChangeOrThePeerIsHeard() {
        val net = VirtualDatagramNet(memory, latencyNanos = 0L)
        val sender = Sender(a, b, 0)
        val link = net.link(a)
        val host = DatagramHost(sender, memory, HostOptions.Default.withWatch(watch(DatagramLayer.Info)))
        val other = DatagramHost(Sender(b, a, 1), memory)
        host.add(a, link)
        other.add(b, net.link(b))
        val lower = DatagramRefusal.PeerRefusal.TooLarge.Over(1000.bytes)
        val lowest = DatagramRefusal.PeerRefusal.TooLarge.Over(576.bytes)
        repeat(20) { link.refusePeer(b, DatagramRefusal.PeerRefusal.Unreachable.Protocol) }
        repeat(2) { link.refusePeer(b, lower) }
        link.refusePeer(b, lowest)
        host.turn(Nanos(0))
        host.turn(Nanos(1))
        assertEquals(1, host.linkCount, "no notice ends the link")
        assertEquals(23, sender.refused.size, "the machine hears each")
        other.turn(Nanos(2))
        host.turn(Nanos(2))
        host.close(Nanos(3))
        other.close(Nanos(3))
        val told =
            recorder
                .recording()
                .of(DatagramLayer)
                .map { it.fact }
                .filterIsInstance<PeerRefused>()
                .map { "${it.why} ${it.run}" }
        assertEquals(
            listOf(
                "Protocol Began",
                "Protocol Ended(20)",
                "$lower Began",
                "$lower Ended(2)",
                "$lowest Began",
                "$lowest Ended(1)",
            ),
            told,
        )
    }

    @Test
    fun aHostWithNoObserverMakesNoFact() {
        val net = VirtualDatagramNet(memory, latencyNanos = 0L)
        val host = DatagramHost(Sender(a, b, 2), memory)
        host.add(a, net.link(a))
        host.turn(Nanos(0))
        host.close(Nanos(1))
        assertEquals(0, recorder.recording().all.size)
    }

    @Test
    fun aLinkLostForGoodIsAProblemWithItsTotalsAndALinkClosedUnderTheHostAWarning() {
        val net = VirtualDatagramNet(memory, latencyNanos = 0L)
        val host = DatagramHost(Sink(), memory, HostOptions.Default.withWatch(watch(DatagramLayer.Warning)))
        val name = Where.Link("udp#9")
        host.add(a, RefusingLink(DatagramRefusal.LinkRefusal.Broken.Io), name)
        host.turn(Nanos(5))
        host.close(Nanos(6))
        val facts = recorder.recording().of(DatagramLayer).map { it.fact }
        val closed = assertIs<LinkEnded>(facts.single(), "nothing under Warning but the end")
        assertEquals(Level.Problem, closed.level)
        assertIs<Closing.Refused>(closed.closing)
        assertEquals(name, closed.at)
        assertTrue(net.takenCount == 0)
    }

    private class RefusingLink(
        private val why: DatagramRefusal.PassRefusal,
    ) : DatagramLink {
        override val info = LinkInfo.Nothing
        override val capability = LinkCapability(SendBatching.OneByOne, ReceiveBatching.OneByOne)
        override val waits: LinkWaits = LinkWaits.Callbacks(LoopWake())

        override fun maxPayload(peer: PeerKey) = PayloadLimit.Unknown

        override fun send(records: SendRecords): SendResult = SendResult.Refused(why)

        override fun receive(into: ReceiveRecords): ReceiveResult = ReceiveResult.Refused(why)

        override fun forget(peer: PeerKey) = Unit

        override fun close(): LinkClosed = LinkClosed.Closed
    }
}
