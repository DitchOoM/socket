@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.VirtualDatagramLink
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val MS = 1_000_000L

/** Two hosts on one virtual network: a client over several local ends, a server over one. */
private class Rig(
    memory: TestMemory,
    clientEnds: List<PeerKey> = listOf(CLIENT_A, CLIENT_B),
    latencyMs: Long = 20,
    server: PeerKey = SERVER,
) {
    val net = VirtualDatagramNet(memory, latencyNanos = latencyMs * MS)
    val serverMachine = StunLikeServer()
    val clientMachine = StunLikeClient(clientEnds, server)
    val clientHost = DatagramHost(clientMachine, memory)
    val serverHost = DatagramHost(serverMachine, memory)
    val clientLinks = clientEnds.map { net.link(it).also { link -> assertSame(LinkAdded.Added, clientHost.add(it, link)) } }
    val serverLink = net.link(SERVER).also { assertSame(LinkAdded.Added, serverHost.add(SERVER, it)) }

    /** Runs both hosts, jumping the clock to whatever is due next, until nothing is: the network, either host. */
    fun run(limit: Long = 100_000 * MS) {
        var guard = 0
        while (guard++ < 10_000) {
            val clientWake = clientHost.turn(net.now)
            val serverWake = serverHost.turn(net.now)
            val next = clientWake.earlier(serverWake).earlier(net.nextDelivery())
            if (next.isIdle) return
            val at = next.fold({ net.now }, { it })
            if (at.raw > limit) return
            net.advanceTo(if (at.raw < net.now.raw) net.now else at)
        }
        error("did not settle")
    }

    companion object {
        val CLIENT_A = PeerKey.v4(5000, 0x0A000001u)
        val CLIENT_B = PeerKey.v4(5001, 0x0A000002u)
        val SERVER = PeerKey.v4(3478, 0x0A000009u)
    }
}

class DatagramHostTests {
    private val memory = TestMemory()

    @AfterTest
    fun giveBack() = memory.releaseAll()

    @Test
    fun aStunLikeRequestAndResponseWorkOverTwoLocalLinksOneMachine() {
        val rig = Rig(memory)
        rig.run()
        assertEquals(Rig.CLIENT_A, rig.clientMachine.mapped[0], "the server saw the first end as it is")
        assertEquals(Rig.CLIENT_B, rig.clientMachine.mapped[1], "and the second")
        assertEquals(
            listOf(Rig.CLIENT_A, Rig.CLIENT_B),
            rig.clientMachine.repliesOn.sortedBy { it.port },
            "each reply came to the end that asked",
        )
        assertEquals(2, rig.serverMachine.served)
        assertEquals(Rig.SERVER, rig.serverMachine.lastOn)
        assertEquals(40 * MS, rig.clientMachine.answeredAt[0], "request and reply, 20 ms each way")
        assertEquals(0, rig.clientMachine.refusals.size)
    }

    @Test
    fun aLostRequestIsSentAgainAtTheTimeTheMachineAskedFor() {
        val rig = Rig(memory, clientEnds = listOf(Rig.CLIENT_A))
        rig.net.dropRule = VirtualDatagramNet.DropRule { _, _, index -> index == 0 }
        rig.run()
        assertEquals(2, rig.clientMachine.sends[0])
        assertEquals(Rig.CLIENT_A, rig.clientMachine.mapped[0])
        assertEquals(500 * MS + 40 * MS, rig.clientMachine.answeredAt[0], "the retransmit left at the RTO, then 20 ms each way")
    }

    @Test
    fun aRequestNeverAnsweredEndsAfterTheLastWaitAndNeedsNoOtherWake() {
        val rig = Rig(memory, clientEnds = listOf(Rig.CLIENT_A))
        rig.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> true }
        rig.run()
        assertEquals(3, rig.clientMachine.sends[0])
        assertTrue(rig.clientMachine.failed[0])
        assertEquals(PeerKey.Unknown, rig.clientMachine.mapped[0])
    }

    @Test
    fun aPeerThatIsNotThereRefusesOnlyItsDatagramAndTheMachineIsToldWhichEnd() {
        val gone = PeerKey.v4(3478, 0x0A0000FFu)
        val net = VirtualDatagramNet(memory)
        val machine = StunLikeClient(listOf(Rig.CLIENT_A, Rig.CLIENT_B), gone)
        val host = DatagramHost(machine, memory)
        host.add(Rig.CLIENT_A, net.link(Rig.CLIENT_A))
        host.add(Rig.CLIENT_B, net.link(Rig.CLIENT_B))
        val wake = host.turn(Nanos(0))
        assertEquals(2, machine.refusals.size)
        assertEquals(setOf(Rig.CLIENT_A, Rig.CLIENT_B), machine.refusals.map { it.on }.toSet())
        assertTrue(machine.refusals.all { it.peer == gone && it.why === DatagramRefusal.PeerRefusal.Unreachable.Host })
        assertEquals(2, host.datagramsRefused)
        assertTrue(wake.fold({ false }, { it.raw == 500 * MS }), "the next wake is the retransmit: $wake")
    }

    @Test
    fun aDatagramOverThePathLimitIsRefusedAsTooLargeWithTheLimit() {
        val net = VirtualDatagramNet(memory)
        val sink = net.link(Rig.SERVER)
        val machine = OneShot(Rig.SERVER, 1300)
        val host = DatagramHost(machine, memory)
        host.add(Rig.CLIENT_A, net.link(Rig.CLIENT_A))
        host.turn(Nanos(0))
        val refusal = machine.refusals.single().why
        assertIs<DatagramRefusal.PeerRefusal.TooLarge.Over>(refusal)
        assertEquals(1200.bytes, refusal.limit)
        net.advanceTo(Nanos(1))
        assertEquals(ReceiveResult.Empty, sink.receive(DatagramInbox(memory, 2, 1500)), "nothing reached the other end")
    }

    @Test
    fun anEndThatIsNoneOfTheHostsHasNoRoomAndTheMachineIsToldOnceEachTime() {
        val net = VirtualDatagramNet(memory)
        net.link(Rig.SERVER)
        val stranger = PeerKey.v4(9, 0x0A0000AAu)
        val machine = OneShot(Rig.SERVER, 10, from = stranger)
        val host = DatagramHost(machine, memory)
        host.add(Rig.CLIENT_A, net.link(Rig.CLIENT_A))
        host.turn(Nanos(0))
        assertEquals(1, machine.refusals.size)
        assertSame(DatagramRefusal.PeerRefusal.NoSuchEnd, machine.refusals[0].why)
        assertEquals(stranger, machine.refusals[0].on)
        assertEquals(0, host.datagramsOut)
        assertTrue(machine.sawNoRoom)
    }

    @Test
    fun noEndNamedMeansTheOnlyLinkAndRefusesWhereThereAreTwo() {
        val net = VirtualDatagramNet(memory)
        val server = net.link(Rig.SERVER)
        val one = OneShot(Rig.SERVER, 10, from = PeerKey.Unknown)
        val oneHost = DatagramHost(one, memory)
        oneHost.add(Rig.CLIENT_A, net.link(Rig.CLIENT_A))
        oneHost.turn(Nanos(0))
        assertEquals(1, oneHost.datagramsOut)
        assertEquals(0, one.refusals.size)

        val two = OneShot(Rig.SERVER, 10, from = PeerKey.Unknown)
        val twoNet = VirtualDatagramNet(memory)
        twoNet.link(Rig.SERVER)
        val twoHost = DatagramHost(two, memory)
        twoHost.add(Rig.CLIENT_A, twoNet.link(Rig.CLIENT_A))
        twoHost.add(Rig.CLIENT_B, twoNet.link(Rig.CLIENT_B))
        twoHost.turn(Nanos(0))
        assertEquals(0, twoHost.datagramsOut)
        assertSame(DatagramRefusal.PeerRefusal.NoSuchEnd, two.refusals.single().why)
        assertEquals(0, server.truncatedCount)
    }

    @Test
    fun aLinkHostedUnderTheWildcardServesAnySpecificEndOnItsPort() {
        val wildcard = PeerKey.v4(3478, 0u)
        val net = VirtualDatagramNet(memory)
        val client = net.link(Rig.CLIENT_A)
        val serverMachine = StunLikeServer()
        val serverHost = DatagramHost(serverMachine, memory)
        val serverLink = net.link(wildcard)
        serverHost.add(wildcard, serverLink)
        val clientMachine = StunLikeClient(listOf(Rig.CLIENT_A), wildcard)
        val clientHost = DatagramHost(clientMachine, memory)
        clientHost.add(Rig.CLIENT_A, client)
        clientHost.turn(Nanos(0))
        serverHost.turn(Nanos(0))
        assertEquals(1, serverMachine.served, "the datagram came to the wildcard end and was answered from it")
        assertEquals(wildcard, serverMachine.lastOn)
        assertEquals(0, serverMachine.refusals.size)
    }

    @Test
    fun aLinkRefusedAsAWholeIsLostOnceAndTheOthersGoOn() {
        val rig = Rig(memory)
        rig.clientLinks[0].close()
        rig.clientHost.turn(rig.net.now)
        rig.clientHost.turn(rig.net.now)
        assertEquals(listOf(Rig.CLIENT_A), rig.clientMachine.lost)
        assertEquals(1, rig.clientHost.linkCount)
        rig.run()
        assertEquals(Rig.CLIENT_B, rig.clientMachine.mapped[1], "the other end still got its answer")
        assertEquals(PeerKey.Unknown, rig.clientMachine.mapped[0])
    }

    @Test
    fun aLocalEndIsHostedOnceAndAnUnknownOneNotAtAll() {
        val net = VirtualDatagramNet(memory)
        val host = DatagramHost(StunLikeServer(), memory)
        val link = net.link(Rig.SERVER)
        assertSame(LinkAdded.Added, host.add(Rig.SERVER, link))
        assertSame(LinkAdded.Duplicate, host.add(Rig.SERVER, link))
        assertSame(LinkAdded.NotAnEnd, host.add(PeerKey.Unknown, link))
        assertEquals(1, host.linkCount)
    }

    @Test
    fun theLimitRisesOnlyAcrossAPathEpoch() {
        val net = VirtualDatagramNet(memory)
        val link = net.link(Rig.CLIENT_A)
        val outbox = DatagramOutbox(link, memory, 4, 1500)
        val first = link.pathEpoch
        assertEquals(PayloadLimit.of(1200), outbox.maxPayload(Rig.SERVER, Rig.CLIENT_A))
        link.lowerMtu(1000)
        assertEquals(PayloadLimit.of(1000), outbox.maxPayload(Rig.SERVER, Rig.CLIENT_A))
        assertEquals(first, outbox.pathEpoch(Rig.CLIENT_A), "stepping down is not a new route")
        assertFailsWith<IllegalArgumentException> { link.lowerMtu(1400) }
        link.changeRoute(1400)
        assertNotEquals(first, outbox.pathEpoch(Rig.CLIENT_A))
        assertEquals(PayloadLimit.of(1400), outbox.maxPayload(Rig.SERVER, Rig.CLIENT_A))
        link.changeRoute(9000)
        assertEquals(PayloadLimit.of(1500), outbox.maxPayload(Rig.SERVER, Rig.CLIENT_A), "held to the slot")
    }

    @Test
    fun aSocketThatWouldBlockKeepsTheDatagramsInOrderAndTheHostWakesToTryAgain() {
        val net = VirtualDatagramNet(memory)
        val received = net.link(Rig.SERVER)
        val real = net.link(Rig.CLIENT_A)
        val gate = Gate(real)
        val machine = Numbered(Rig.SERVER, 3)
        val host = DatagramHost(machine, memory)
        host.add(Rig.CLIENT_A, gate)
        gate.blocked = true
        val wake = host.turn(Nanos(0))
        assertEquals(0, host.datagramsOut)
        assertTrue(wake.fold({ false }, { it.raw > 0 }), "a blocked send asks for another turn: $wake")
        gate.blocked = false
        host.turn(Nanos(1_000_000))
        assertEquals(3, host.datagramsOut)
        val into = DatagramInbox(memory, 8, 1500)
        assertEquals(3, (received.receive(into) as ReceiveResult.Got).count)
        assertEquals(listOf(0L, 1L, 2L), (0 until 3).map { into.view(it).readLong() })
    }

    @Test
    fun aLinkThatSignalsRoomGetsNoRetryTimerAndTheHostSaysItAwaitsRoom() {
        val net = VirtualDatagramNet(memory)
        val received = net.link(Rig.SERVER)
        val gate = Gate(net.link(Rig.CLIENT_A), RoomWake.Signalled)
        val host = DatagramHost(Numbered(Rig.SERVER, 3), memory)
        host.add(Rig.CLIENT_A, gate)
        gate.blocked = true
        assertTrue(host.turn(Nanos(0)).isIdle, "no timer: the socket's writability is the wake")
        assertTrue(host.awaitingRoom)
        gate.blocked = false
        host.turn(Nanos(1))
        assertEquals(3, host.datagramsOut)
        assertTrue(!host.awaitingRoom)
        assertEquals(3, (received.receive(DatagramInbox(memory, 8, 1500)) as ReceiveResult.Got).count)
    }

    @Test
    fun aFullInterfaceQueueIsWaitedOutOnTheLoopsTimerInOrderAndWithABoundedNumberOfPasses() {
        val n = 5
        val net = VirtualDatagramNet(memory)
        val received = net.link(Rig.SERVER)
        // A link that signals room: before, the host called this a socket with no room and the driver watched the socket for writes,
        // which a socket that takes writes answers at once, turn after turn, until the queue drained.
        val queue = QueueFull(net.link(Rig.CLIENT_A), answers = n)
        val host = DatagramHost(Numbered(Rig.SERVER, 3), memory)
        host.add(Rig.CLIENT_A, queue)
        var now = Nanos(0)
        var turns = 0
        while (host.datagramsOut < 3) {
            val wake = host.turn(now)
            turns++
            assertTrue(!host.awaitingRoom, "the socket is not what is full: no write wait (turn $turns)")
            assertTrue(turns <= n + 1, "one turn per answer, then it goes: $turns turns")
            // Virtual time: the loop sleeps until the host's wake, which must be a time and not "when the socket takes writes".
            now = wake.fold({ if (host.datagramsOut == 3L) now else error("a full queue asks for a timer, not for room") }, { it })
        }
        assertEquals(n + 1, turns)
        assertEquals(n + 1, queue.sends)
        assertTrue(now.raw >= n * 1_000_000L, "the retries waited on the clock, ${now.raw} ns")
        val into = DatagramInbox(memory, 8, 1500)
        assertEquals(3, (received.receive(into) as ReceiveResult.Got).count)
        assertEquals(listOf(0L, 1L, 2L), (0 until 3).map { into.view(it).readLong() })
    }

    @Test
    fun datagramsLargerThanASlotAreCountedAndNeverHandedToTheMachine() {
        val net = VirtualDatagramNet(memory, slotBytes = 600)
        val probe = Probe()
        val host = DatagramHost(probe, memory, DatagramSlots(count = 4, bytes = 100))
        host.add(Rig.SERVER, net.link(Rig.SERVER))
        val sender = net.link(Rig.CLIENT_A)
        val outbox = DatagramOutbox(sender, memory, 4, 600)
        val block = outbox.buffer(Rig.CLIENT_A)
        block.writeLong(1L)
        block.writeLong(2L)
        repeat(20) { block.writeLong(0L) }
        assertEquals(Put.Taken, outbox.cut(Rig.SERVER))
        val small = outbox.buffer(Rig.CLIENT_A)
        small.writeLong(7L)
        assertEquals(Put.Taken, outbox.cut(Rig.SERVER))
        sender.send(outbox)
        host.turn(Nanos(0))
        assertEquals(1L, host.datagramsTruncated)
        assertEquals(listOf(7L), probe.firstLongs)
    }

    @Test
    fun theMachineSeesTheLentWindowAndTheBlockIsWholeAgainAfterward() {
        val net = VirtualDatagramNet(memory)
        val server = net.link(Rig.SERVER)
        val client = net.link(Rig.CLIENT_A)
        val probe = Probe()
        val host = DatagramHost(probe, memory, DatagramSlots(4, 64))
        host.add(Rig.SERVER, server)
        val out = DatagramOutbox(client, memory, 4, 64)
        val payload = memory.allocate(8.bytes)
        payload.writeLong(7L)
        payload.resetForRead()
        assertEquals(Put.Taken, out.put(Rig.SERVER, Rig.CLIENT_A, payload))
        client.send(out)
        out.consume(1)
        host.turn(Nanos(0))
        assertEquals(listOf(8), probe.lengths)
        assertEquals(listOf(7L), probe.firstLongs)
        assertEquals(listOf(Rig.CLIENT_A), probe.froms)
        assertEquals(listOf(Rig.SERVER), probe.ons)
    }

    /** Sends one datagram of [size] bytes to [to] at the first flush, from [from] when it names an end, else the first one. */
    private class OneShot(
        val to: PeerKey,
        val size: Int,
        val from: PeerKey = Rig.CLIENT_A,
    ) : Recording() {
        var done = false
        var sawNoRoom = false

        override fun onDatagram(
            from: PeerKey,
            on: PeerKey,
            payload: ReadBuffer,
            mark: Ecn,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            if (done) return DatagramWake.Idle
            val buffer = out.buffer(from)
            if (buffer.remaining() == 0) {
                sawNoRoom = true
                done = true
                return DatagramWake.Idle
            }
            repeat(size) { buffer.writeByte(1) }
            done = out.cut(to) == Put.Taken || size > 1500
            return DatagramWake.Idle
        }
    }

    /** Sends [count] datagrams numbered from 0 in one flush. */
    private class Numbered(
        val to: PeerKey,
        val count: Int,
    ) : Recording() {
        var next = 0

        override fun onDatagram(
            from: PeerKey,
            on: PeerKey,
            payload: ReadBuffer,
            mark: Ecn,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            while (next < count) {
                val buffer = out.buffer(Rig.CLIENT_A)
                buffer.writeLong(next.toLong())
                if (out.cut(to) == Put.Full) break
                next++
            }
            return DatagramWake.Idle
        }
    }

    private class Probe : Recording() {
        val lengths = ArrayList<Int>()
        val firstLongs = ArrayList<Long>()
        val froms = ArrayList<PeerKey>()
        val ons = ArrayList<PeerKey>()

        override fun onDatagram(
            from: PeerKey,
            on: PeerKey,
            payload: ReadBuffer,
            mark: Ecn,
            now: Nanos,
        ) {
            lengths += payload.remaining()
            firstLongs += payload.readLong()
            froms += from
            ons += on
        }

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake = DatagramWake.Idle
    }

    /** A link whose socket can be full: while [blocked] it takes nothing. */
    private class Gate(
        private val inner: VirtualDatagramLink,
        override val roomWake: RoomWake = RoomWake.Poll,
    ) : DatagramLink by inner {
        var blocked = false

        override val sendWait: SendWait get() = if (blocked) SendWait.SocketFull else SendWait.Open

        override fun send(records: SendRecords): SendResult {
            if (!blocked) return inner.send(records)
            records.settle(0, RecordOutcome.WouldBlock)
            return SendResult.Took(0)
        }
    }

    /**
     * A link whose interface queue is full for [answers] sends (`ENOBUFS`) although its socket takes writes: it answers
     * [RecordOutcome.NoBuffers] and [SendWait.QueueFull] each time, then sends as the inner link does. [sends] counts the calls.
     */
    private class QueueFull(
        private val inner: VirtualDatagramLink,
        private var answers: Int,
        override val roomWake: RoomWake = RoomWake.Signalled,
    ) : DatagramLink by inner {
        var sends = 0
            private set
        private var waiting = SendWait.Open

        override val sendWait: SendWait get() = waiting

        override fun send(records: SendRecords): SendResult {
            sends++
            if (answers == 0) {
                waiting = SendWait.Open
                return inner.send(records)
            }
            answers--
            waiting = SendWait.QueueFull
            records.settle(0, RecordOutcome.NoBuffers)
            return SendResult.Took(0)
        }
    }
}
