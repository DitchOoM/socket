@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LinkAdded
import com.ditchoom.io.datagram.LinkFacts
import com.ditchoom.io.datagram.LinkFamilies
import com.ditchoom.io.datagram.LinkGroupReach
import com.ditchoom.io.datagram.LinkHonours
import com.ditchoom.io.datagram.LinkTells
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendOptions
import com.ditchoom.io.datagram.Via
import com.ditchoom.io.datagram.receive
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What one datagram of a group said of itself. */
internal class Heard(
    val value: Int,
    val from: PeerKey,
    val on: PeerKey,
    val group: PeerKey,
    val via: Via,
    val hops: HopLimit,
)

/** Whether a system's loopback device obeys [GroupLoop.Silent]. */
internal enum class LoopbackDevice {
    ObeysTheSender,

    /** Linux: whatever is sent out of `lo` comes in on it. */
    LoopsByItself,

    /**
     * Windows: not the device but the hearing socket decides, on every interface: a silent link hears nothing of this host's. And its loopback has
     * no route to a group until a socket of this host joins it there (`WSAENETUNREACH`); the route stays when the last member leaves, so a datagram
     * to a group with no member is refused or goes out, by what ran on the host before.
     */
    TheHearerDecides,
}

/**
 * Multicast on every engine that has it, over real sockets. IPv4 runs on the loopback, which every kernel gives a group's datagrams back on;
 * IPv6 on the first interface that does, and says so when a host has none. The groups are this test's own (administratively or
 * interface scoped, one hop), so nothing on a network hears or answers them.
 *
 * That something is not heard is never waited for: a second datagram is sent after it, and is the first one heard.
 */
internal abstract class GroupLinkContract {
    protected abstract val engine: DatagramEngine

    /** What this system's loopback does with a datagram to a group that asked not to be heard here. */
    protected abstract val loopbackOf: LoopbackDevice

    /** This host's interfaces a group of [stack] can be tried on: the loopback first. */
    protected abstract fun groupInterfaces(stack: GroupStack): List<Via>

    private val rigs = ArrayList<LinkRig>()

    @AfterTest
    fun closeAll() = rigs.forEach { it.close() }

    private val loopback: Via get() = groupInterfaces(GroupStack.V4).first()

    private fun open(
        bind: LinkBind,
        hops: HopLimit = HopLimit.Unknown,
    ): LinkRig =
        LinkRig(
            openOn(engine, LinkSpec.of(bind, NetworkBinding.DefaultRoute).withBatching(UdpBatching.OneDatagramPerCall).withHopLimit(hops)),
            slots = 1,
        ).also {
            rigs +=
                it
        }

    private fun group(
        stack: GroupStack = GroupStack.V4,
        port: Int = 0,
        sharing: GroupPort = GroupPort.Shared,
        loop: GroupLoop = GroupLoop.HearOwn,
        hops: HopLimit = HopLimit.Unknown,
    ): LinkRig =
        open(
            LinkBind.Group
                .of(stack)
                .withPort(port)
                .withSharing(sharing)
                .withLoop(loop),
            hops,
        )

    private fun LinkRig.say(
        value: Int,
        to: PeerKey,
        with: SendOptions,
    ): RecordOutcome {
        outbox.buffer(PeerKey.Unknown).writeByte(value.toByte())
        outbox.cut(to, with)
        return flush().single()
    }

    private fun LinkRig.hear(): Heard {
        while (true) {
            when (val result = link.receive(inbox)) {
                is ReceiveResult.Got, is ReceiveResult.Backlog -> {
                    val heard =
                        Heard(
                            inbox.view(0).readByte().toInt(),
                            inbox.peer(0),
                            inbox.arrivedOn(0),
                            inbox.group(0),
                            inbox.via(0),
                            inbox.hopLimit(0),
                        )
                    inbox.release()
                    return heard
                }
                ReceiveResult.Empty -> awaitReadable()
                is ReceiveResult.Refused -> error("refused: ${result.refusal}")
                is ReceiveResult.PeerRefused -> Unit
            }
        }
    }

    private fun LinkRig.join(
        group: PeerKey,
        via: Via,
    ) = assertSame(GroupChange.Done, opened.groups.join(group, via), "join of $group on $via")

    private fun v4(
        last: Int,
        port: Int = 0,
    ) = PeerKey.v4(port, GROUP_V4 + last)

    private fun on(via: Via) = SendOptions.Plain.via(via).hopLimit(1)

    @Test
    fun aGroupIsHeardOnceJoinedAndEachDatagramSaysWhatTheLinkTells() {
        val hearer = group()
        val port = hearer.local.port
        val speaker = group()
        hearer.join(v4(1), loopback)
        val unheard = speaker.say(1, v4(2, port), on(loopback))
        val refusal = (unheard as? RecordOutcome.Refused)?.reason
        if (loopbackOf != LoopbackDevice.TheHearerDecides || refusal != DatagramRefusal.PeerRefusal.Unreachable.Interface) {
            assertSame(RecordOutcome.Sent, unheard, "a group nobody joined: $refusal")
        }
        assertSame(RecordOutcome.Sent, speaker.say(2, v4(1, port), on(loopback)))
        val heard = hearer.hear()
        assertEquals(2, heard.value, "the group it did not join was heard")
        assertEquals(speaker.local.port, heard.from.port)
        val tells = hearer.link.info[LinkFacts.Tells]
        assertEquals(if (LinkTells.Group in tells) v4(1, port) else PeerKey.Unknown, heard.group)
        assertEquals(if (LinkTells.ArrivalInterface in tells) loopback else Via.Unknown, heard.via)
        assertEquals(if (LinkTells.HopLimit in tells) HopLimit.of(1) else HopLimit.Unknown, heard.hops)
        assertEquals(PeerKey.Unknown, heard.on, "a group is never the end it arrived on")
    }

    @Test
    fun aDatagramToThisHostIsToldApartFromOneToAGroup() {
        val hearer = group()
        val speaker = group()
        hearer.join(v4(1), loopback)
        speaker.say(3, loopback4(hearer.local.port), SendOptions.Plain)
        val heard = hearer.hear()
        assertEquals(PeerKey.Unknown, heard.group)
        val tells = hearer.link.info[LinkFacts.Tells]
        assertEquals(if (LinkTells.ArrivalAddress in tells) loopback4(hearer.local.port) else PeerKey.Unknown, heard.on)
    }

    @Test
    fun twoLinksThatShareAPortEachHearTheirGroupsAndOneThatDoesNotShareIsRefused() {
        val first = group()
        val port = first.local.port
        val second = group(port = port)
        val alone = engine.open(LinkSpec.of(LinkBind.Group.of(GroupStack.V4).withPort(port), NetworkBinding.DefaultRoute))
        assertSame(DatagramRefusal.Address.InUse, assertIs<Opened.Refused>(alone).refusal)
        first.join(v4(1), loopback)
        second.join(v4(1), loopback)
        second.join(v4(2), loopback)
        val speaker = group()
        speaker.say(4, v4(2, port), on(loopback))
        speaker.say(5, v4(1, port), on(loopback))
        assertEquals(5, first.hear().value, "the first link did not join the second one's other group")
        assertEquals(listOf(4, 5), listOf(second.hear().value, second.hear().value))
    }

    /** The port the system's own responder holds: the open that name hiding needs, beside whatever is there, twice, in both families. */
    @Test
    fun theMdnsPortIsSharedWithWhateverHoldsItInBothFamilies() {
        sharesTheMdnsPort(GroupStack.V4)
        onIpv6(engine) { sharesTheMdnsPort(GroupStack.V6) }
    }

    private fun sharesTheMdnsPort(stack: GroupStack) {
        val first = group(stack, MDNS_PORT)
        val second = group(stack, MDNS_PORT)
        assertEquals(MDNS_PORT, first.local.port)
        assertEquals(MDNS_PORT, second.local.port)
        assertSame(if (stack == GroupStack.V4) LinkFamilies.V4 else LinkFamilies.V6, first.link.info[LinkFacts.Families])
    }

    /** Says each datagram's first byte to whoever waits for it. */
    private class TellsWhatItHeard(
        private val heard: Channel<Int>,
    ) : DatagramMachine by NumberedEcho(0) {
        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) {
            heard.trySend(d.payload.get(d.payload.position()).toInt())
        }

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake = DatagramWake.Idle
    }

    /** On a shared loop a group's link stands beside an ordinary one of the same machine. */
    @Test
    fun aMachineOnASharedLoopHearsItsGroupAndItsOwnAddress(): TestResult =
        runTest {
            val loops = SharedLinkLoops(engine, TransportConfig.Default.clocks.monotonic, linkTestFactory)
            try {
                val heard = Channel<Int>(Channel.UNLIMITED)
                val loop = loops.host(TellsWhatItHeard(heard))
                val toGroup = openOn(engine, LinkSpec.of(LinkBind.Group.of(GroupStack.V4), NetworkBinding.DefaultRoute))
                val own = openOn(engine, LinkSpec.of(LinkBind.At(loopback4()), NetworkBinding.DefaultRoute))
                assertSame(GroupChange.Done, toGroup.groups.join(v4(1), loopback))
                val added = CompletableDeferred<List<LinkAdded>>()
                loop.post { host, _ -> added.complete(listOf(toGroup, own).map { host.add(it.local, it.link) }) }
                assertEquals(List<LinkAdded>(2) { LinkAdded.Added }, added.await())
                val speaker = group()
                speaker.say(41, v4(1, toGroup.local.port), on(loopback))
                assertEquals(41, heard.receive())
                speaker.say(42, own.local, SendOptions.Plain)
                assertEquals(42, heard.receive())
            } finally {
                loops.close()
            }
        }

    @Test
    fun aGroupThatWasLeftIsNotHeardAndCanBeJoinedAgain() {
        val hearer = group()
        val port = hearer.local.port
        val speaker = group()
        hearer.join(v4(1), loopback)
        hearer.join(v4(2), loopback)
        assertSame(GroupChange.Done, hearer.opened.groups.leave(v4(1), loopback))
        speaker.say(6, v4(1, port), on(loopback))
        speaker.say(7, v4(2, port), on(loopback))
        assertEquals(7, hearer.hear().value, "a group that was left was heard")
        hearer.join(v4(1), loopback)
        speaker.say(8, v4(1, port), on(loopback))
        assertEquals(8, hearer.hear().value)
    }

    @Test
    fun everyChangeThatCannotBeMadeIsRefusedByNameAndTheLinkGoesOn() {
        val hearer = group()
        val groups = hearer.opened.groups

        fun refusal(change: GroupChange) = assertIs<GroupChange.Refused>(change).refusal
        assertSame(DatagramRefusal.Group.NotAGroup, refusal(groups.join(loopback4(), loopback)), "an address that is no group")
        assertSame(
            DatagramRefusal.Group.NotAGroup,
            refusal(groups.join(PeerKey.v6(0, GROUP_V6_HI, 1L), loopback)),
            "a group of the other family",
        )
        assertSame(DatagramRefusal.Group.NotAGroup, refusal(groups.join(v4(1), loopback, GroupSource.Only(v4(2)))), "a group as a sender")
        assertSame(DatagramRefusal.Group.NoSuchInterface, refusal(groups.join(v4(1), NO_INTERFACE)))
        assertSame(DatagramRefusal.Group.NoSuchInterface, refusal(groups.join(v4(1), Via.Unknown)), "no interface was named")
        assertSame(DatagramRefusal.Group.NotJoined, refusal(groups.leave(v4(1), loopback)))
        hearer.join(v4(1), loopback)
        assertSame(DatagramRefusal.Group.AlreadyJoined, refusal(groups.join(v4(1), loopback)))
        group().say(9, v4(1, hearer.local.port), on(loopback))
        assertEquals(9, hearer.hear().value)
        val plain = open(LinkBind.At(loopback4()))
        assertSame(GroupChange.NotAGroupLink, plain.opened.groups.join(v4(1), loopback))
        assertSame(LinkGroupReach.NotAGroupLink, plain.link.info[LinkFacts.Groups])
        val reach = hearer.link.info[LinkFacts.Groups]
        assertNotEquals(LinkGroupReach.NotAGroupLink, reach)
        val tellsGroup = LinkTells.Group in hearer.link.info[LinkFacts.Tells]
        if (reach == LinkGroupReach.Ready) assertTrue(tellsGroup, "ready, and a datagram does not say that it was sent to a group")
        if (reach == LinkGroupReach.ReadyUntold) assertFalse(tellsGroup)
    }

    /**
     * An address of one interface (its scope) sent out of another is refused as that datagram, on every engine and whether the other exists or
     * not: Linux calls it an invalid argument, which must not pass for a broken socket. The next datagram goes.
     */
    @Test
    fun aDatagramWhoseAddressAndOptionNameTwoInterfacesIsRefusedAndTheLinkGoesOn() =
        onIpv6(engine) {
            val speaker = group(GroupStack.V6)
            val here = groupInterfaces(GroupStack.V6).first()
            val scope = here.fold(known = { it.value.toInt() }, unknown = { 0 })
            val others = groupInterfaces(GroupStack.V6).drop(1) + NO_INTERFACE
            for (other in others) {
                val outcome = speaker.say(20, PeerKey.v6(9, GROUP_V6_HI, 1L, scope), on(other))
                val refused = assertIs<RecordOutcome.Refused>(outcome, "scope $scope out of $other")
                assertSame(DatagramRefusal.PeerRefusal.Unreachable.Interface, refused.reason)
            }
            val hearer = open(LinkBind.At(loopback6()))
            assertSame(RecordOutcome.Sent, speaker.say(21, hearer.local, SendOptions.Plain))
            assertEquals(21, hearer.hear().value)
        }

    @Test
    fun aGroupLinkOfOnePeerIsAContradictionAndIsRefused() {
        val spec = LinkSpec.of(LinkBind.Group.of(GroupStack.V4), NetworkBinding.DefaultRoute).withPeering(Peering.OnePeer(loopback4(9)))
        assertIs<Opened.Refused>(engine.open(spec))
    }

    @Test
    fun aGroupJoinedFromOneSenderIsNotHeardFromAnother() {
        val hearer = group()
        val port = hearer.local.port
        val speaker = group()
        // The loopback's datagrams leave from its own address: joined from that one, and for another group from an address nobody has here.
        assertSame(GroupChange.Done, hearer.opened.groups.join(v4(1), loopback, GroupSource.Only(PeerKey.v4(0, 0xC0000201L))))
        assertSame(GroupChange.Done, hearer.opened.groups.join(v4(2), loopback, GroupSource.Only(senderOnLoopback(speaker))))
        speaker.say(10, v4(1, port), on(loopback))
        speaker.say(11, v4(2, port), on(loopback))
        assertEquals(11, hearer.hear().value, "a sender the link did not ask for was heard")
    }

    /** The address a datagram sent out of the loopback says it comes from, as this host has it: heard once, not assumed. */
    private fun senderOnLoopback(speaker: LinkRig): PeerKey {
        val ear = group()
        ear.join(v4(9), loopback)
        speaker.say(12, v4(9, ear.local.port), on(loopback))
        val from = ear.hear().from
        return PeerKey.v4(0, from.ipv4)
    }

    /**
     * On every interface that gives a group's datagrams back at all, what a silent link says is not heard, except where the loopback device
     * itself does the looping ([loopbackOf]). The loud datagram goes the same way after the silent one, so what is heard before it is decided.
     * The marker says when to stop looking, and comes by the loopback: it may overtake what another interface gives back (seen on macOS, whose
     * interfaces each have a thread of their own). Such an interface tells nothing this time, and each one has a hearer of its own, so what
     * comes late is never taken for the next one's.
     */
    @Test
    fun aLinkThatIsSilentIsNotHeardByThisHost() {
        val silent = group(loop = GroupLoop.Silent)
        val loud = group()
        val marker = open(LinkBind.At(loopback4()))
        for (via in groupInterfaces(GroupStack.V4)) {
            val hearer = group()
            val port = hearer.local.port
            if (hearer.opened.groups.join(v4(1), via) != GroupChange.Done) continue
            silent.say(13, v4(1, port), on(via))
            loud.say(14, v4(1, port), on(via))
            marker.queue(loopback4(port), bytesOf(MARKER))
            marker.flush()
            // A Wi-Fi access point sends a group's datagram back to its sender, which then hears it twice: once from this host, once from there.
            val heard = generateSequence { hearer.hear().value.takeIf { it != MARKER } }.toList().distinct()
            assertSame(GroupChange.Done, hearer.opened.groups.leave(v4(1), via))
            val expected =
                when (loopbackOf) {
                    LoopbackDevice.ObeysTheSender -> listOf(14)
                    LoopbackDevice.LoopsByItself -> if (via == loopback) listOf(13, 14) else listOf(14)
                    LoopbackDevice.TheHearerDecides -> listOf(13, 14)
                }
            // An interface that gives nothing back says nothing of the option.
            if (heard.isNotEmpty() || via == loopback) assertEquals(expected, heard, "on $via")
        }
    }

    @Test
    fun theLinksOwnHopLimitIsWhatADatagramThatAsksForNoneGoesOutWith() {
        val hearer = group()
        if (LinkTells.HopLimit !in hearer.link.info[LinkFacts.Tells]) return
        hearer.join(v4(1), loopback)
        val speaker = group(hops = HopLimit.of(255))
        val to = v4(1, hearer.local.port)
        speaker.say(15, to, SendOptions.Plain.via(loopback))
        assertEquals(HopLimit.of(255), hearer.hear().hops)
        speaker.say(16, to, SendOptions.Plain.via(loopback).hopLimit(3))
        assertEquals(HopLimit.of(3), hearer.hear().hops)
        speaker.say(17, to, SendOptions.Plain.via(loopback))
        assertEquals(HopLimit.of(255), hearer.hear().hops, "one datagram's hop limit stayed with the link")
    }

    @Test
    fun anInterfaceThatIsNotThereRefusesThatDatagramAloneAndTheNextOneGoes() {
        val hearer = group()
        hearer.join(v4(1), loopback)
        val speaker = group()
        assertTrue(LinkHonours.GroupVia in speaker.link.info[LinkFacts.Honours])
        val to = v4(1, hearer.local.port)
        val outcome = speaker.say(18, to, on(NO_INTERFACE))
        assertSame(DatagramRefusal.PeerRefusal.Unreachable.Interface, assertIs<RecordOutcome.Refused>(outcome).reason)
        assertSame(RecordOutcome.Sent, speaker.say(19, to, on(loopback)))
        assertEquals(19, hearer.hear().value)
    }

    @Test
    fun aLinkReopenedInPlaceIsStillAMemberOfItsGroups() {
        val hearer = group()
        hearer.join(v4(1), loopback)
        assertSame(Reopened.SameEndpoint, hearer.reopen())
        group().say(20, v4(1, hearer.local.port), on(loopback))
        assertEquals(20, hearer.hear().value)
        assertSame(DatagramRefusal.Group.AlreadyJoined, assertIs<GroupChange.Refused>(hearer.opened.groups.join(v4(1), loopback)).refusal)
    }

    @Test
    fun aGroupOfIpv6IsHeardWithItsInterfaceAsItsScope() = onIpv6(engine) { hearAGroupOfIpv6() }

    private fun hearAGroupOfIpv6() {
        val hearer = group(GroupStack.V6)
        val port = hearer.local.port
        val speaker = group(GroupStack.V6)
        val marker = open(LinkBind.At(loopback6()))
        val group = PeerKey.v6(port, GROUP_V6_HI, 0xD4747L)
        for ((n, via) in groupInterfaces(GroupStack.V6).withIndex()) {
            if (hearer.opened.groups.join(group, via) != GroupChange.Done) continue
            // An interface may take a datagram to a group and give nothing back (a tunnel): the marker sent after it says when to stop looking.
            speaker.say(n, group, on(via))
            marker.queue(loopback6(port), bytesOf(MARKER))
            marker.flush()
            val before = generateSequence { hearer.hear().takeIf { it.value != MARKER } }.toList()
            val heard = before.firstOrNull { it.value == n }
            if (heard != null) {
                val tells = hearer.link.info[LinkFacts.Tells]
                val index = via.fold(known = { it.value.toInt() }, unknown = { 0 })
                val said = PeerKey.v6(port, GROUP_V6_HI, 0xD4747L, index)
                assertEquals(if (LinkTells.Group in tells) said else PeerKey.Unknown, heard.group)
                assertEquals(if (LinkTells.ArrivalInterface in tells) via else Via.Unknown, heard.via)
                return
            }
            assertSame(GroupChange.Done, hearer.opened.groups.leave(group, via))
        }
        println("SKIPPED IPv6 groups: no interface of this host gives a group's datagrams back")
    }

    private companion object {
        /** 239.255.13.0, less the last number: administratively scoped (RFC 2365). */
        const val GROUP_V4 = 0xEFFF0D00L

        /** ff12::/16: transient, link-local. */
        const val GROUP_V6_HI = -0x00EE_0000_0000_0000L
        const val MDNS_PORT = 5353
        const val MARKER = 99
        val NO_INTERFACE = Via.of(InterfaceIndex(0x7FFF_FFF0L))
    }
}
