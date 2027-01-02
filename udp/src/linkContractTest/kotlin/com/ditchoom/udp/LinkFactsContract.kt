@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.buffer.MiB
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.Dscp
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LinkFacts
import com.ditchoom.io.datagram.LinkFamilies
import com.ditchoom.io.datagram.LinkHonours
import com.ditchoom.io.datagram.LinkTells
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendFragmentation
import com.ditchoom.io.datagram.SendMark
import com.ditchoom.io.datagram.SendOptions
import com.ditchoom.io.datagram.Via
import com.ditchoom.io.datagram.receive
import com.ditchoom.testshared.onAPortNoSystemHandsOut
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.datagram.close
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

/**
 * What a link says of itself ([com.ditchoom.sansio.LinkInfo]) against what its real sockets do, one fact at a time: a fact that is told
 * arrives, one that is not stays unknown, an option that is honoured has its effect.
 */
internal abstract class LinkFactsContract {
    protected abstract val engine: DatagramEngine

    private val rigs = ArrayList<LinkRig>()

    @AfterTest
    fun closeAll() = rigs.forEach { it.close() }

    private fun rig(
        bind: LinkBind,
        slotBytes: Int = 1500,
        hops: HopLimit = HopLimit.Unknown,
    ): LinkRig = LinkRig(openOn(engine, roomy(bind, hops)), slots = 1, slotBytes).also { rigs += it }

    private fun roomy(
        bind: LinkBind,
        hops: HopLimit = HopLimit.Unknown,
    ): LinkSpec {
        // Room for a datagram of the largest size: macOS takes none over 9216 bytes with the buffer it gives by default.
        val room = SocketBufferSizes.Sized(send = 1.MiB, receive = 1.MiB)
        return LinkSpec
            .of(bind, NetworkBinding.DefaultRoute)
            .withBatching(UdpBatching.OneDatagramPerCall)
            .withBuffers(room)
            .withHopLimit(hops)
    }

    /** A rig on [bind], or null when somebody else holds that port. */
    private fun rigUnlessHeld(bind: LinkBind): LinkRig? =
        when (val opened = engine.open(roomy(bind))) {
            is Opened.Link -> LinkRig(opened, slots = 1).also { rigs += it }
            is Opened.Refused -> assertSame(DatagramRefusal.Address.InUse, opened.refusal).let { null }
        }

    private fun LinkRig.tells(fact: LinkTells) = fact in link.info[LinkFacts.Tells]

    private fun LinkRig.honours(option: LinkHonours) = option in link.info[LinkFacts.Honours]

    /** Sends one byte and answers what became of it. */
    private fun LinkRig.say(
        to: PeerKey,
        with: SendOptions = SendOptions.Plain,
        from: PeerKey = PeerKey.Unknown,
        bytes: Int = 1,
    ): RecordOutcome {
        val buffer = outbox.buffer(from)
        repeat(bytes) { buffer.writeByte(1) }
        outbox.cut(to, with)
        return flush().single()
    }

    /** Waits for one datagram and leaves it in slot 0 of the inbox. */
    private fun LinkRig.await() {
        while (true) {
            when (val result = link.receive(inbox)) {
                is ReceiveResult.Got, is ReceiveResult.Backlog -> return
                ReceiveResult.Empty -> awaitReadable()
                is ReceiveResult.Refused -> error("refused: ${result.refusal}")
                is ReceiveResult.PeerRefused -> Unit
            }
        }
    }

    private val wildcards =
        listOf(
            WildcardStack.V4 to loopback4(),
            WildcardStack.Dual to loopback4(),
            WildcardStack.Dual to loopback6(),
            WildcardStack.V6 to loopback6(),
        )

    /** Every wildcard this engine opens on this host, with a sender's address of a family it takes. */
    private fun onEachWildcard(body: (LinkRig, LinkRig, PeerKey) -> Unit) {
        for ((stack, from) in wildcards) {
            // A family this host has not, or a stack this engine opens none of, is refused by name: other tests hold it to that.
            if (engine.open(LinkSpec.of(LinkBind.At(from), NetworkBinding.DefaultRoute)).alsoClosed() is Opened.Refused) continue
            if (engine.open(LinkSpec.of(LinkBind.Wildcard.of(stack), NetworkBinding.DefaultRoute)).alsoClosed() is Opened.Refused) continue
            val hearer = rig(LinkBind.Wildcard.of(stack))
            val at = if (from.family == PeerFamily.V4) loopback4(hearer.local.port) else loopback6(hearer.local.port)
            body(hearer, rig(LinkBind.At(from)), at)
        }
    }

    private fun Opened.alsoClosed(): Opened {
        if (this is Opened.Link) link.close()
        return this
    }

    @Test
    fun theArrivalAddressIsToldWhereItIsSaidToBe() =
        onEachWildcard { hearer, speaker, at ->
            speaker.say(at)
            hearer.await()
            assertEquals(if (hearer.tells(LinkTells.ArrivalAddress)) at else PeerKey.Unknown, hearer.inbox.arrivedOn(0))
            assertEquals(PeerKey.Unknown, hearer.inbox.group(0))
        }

    @Test
    fun theArrivalInterfaceIsToldWhereItIsSaidToBe() =
        onEachWildcard { hearer, speaker, at ->
            speaker.say(at)
            hearer.await()
            assertEquals(hearer.tells(LinkTells.ArrivalInterface), hearer.inbox.via(0) != Via.Unknown)
        }

    @Test
    fun theMarkIsToldWhereItIsSaidToBe() =
        onEachWildcard { hearer, speaker, at ->
            if (hearer.tells(LinkTells.Mark)) check(speaker.honours(LinkHonours.Mark)) { "an engine that reads the mark sends it" }
            speaker.say(at, SendOptions.Plain.mark(SendMark.Ect0))
            hearer.await()
            assertSame(if (hearer.tells(LinkTells.Mark)) Ecn.Ect0 else Ecn.Unknown, hearer.inbox.mark(0))
        }

    /** The hop limit is asked for by group links only: any other says that it does not tell it, and does not. */
    @Test
    fun theHopLimitIsToldWhereItIsSaidToBe() =
        onEachWildcard { hearer, speaker, at ->
            speaker.say(at)
            hearer.await()
            assertEquals(hearer.tells(LinkTells.HopLimit), hearer.inbox.hopLimit(0) != HopLimit.Unknown)
        }

    @Test
    fun aHopLimitThatIsHonouredArrivesForOneDatagramAndTheLinksOwnForTheNext() {
        val groupBind = LinkBind.Group.of(GroupStack.V4)
        val hearer = rig(groupBind)
        val probe = rig(groupBind)
        if (!hearer.tells(LinkTells.HopLimit) || !probe.honours(LinkHonours.HopLimit)) return
        val speaker = rig(LinkBind.At(loopback4()), hops = HopLimit.of(200))
        val at = loopback4(hearer.local.port)
        for ((asked, arrives) in listOf(SendOptions.Plain.hopLimit(7) to 7, SendOptions.Plain to 200)) {
            speaker.say(at, asked)
            hearer.await()
            assertEquals(HopLimit.of(arrives), hearer.inbox.hopLimit(0))
        }
    }

    /** A dual-stack socket says that it varies the hop limit only where it does for both families it sends to. */
    @Test
    fun aDualStackLinkThatHonoursAHopLimitDoesSoForAnIpv4Peer() =
        onIpv6(engine) {
            val hearer = rig(LinkBind.Group.of(GroupStack.V4))
            val speaker = rig(LinkBind.Wildcard.of(WildcardStack.Dual))
            if (hearer.tells(LinkTells.HopLimit) && speaker.honours(LinkHonours.HopLimit)) {
                speaker.say(loopback4(hearer.local.port), SendOptions.Plain.hopLimit(7))
                hearer.await()
                assertEquals(HopLimit.of(7), hearer.inbox.hopLimit(0))
            }
        }

    /** What the kernel makes of the code point is read back in qnet's own test, on each kernel; here the datagram goes, its mark untouched. */
    @Test
    fun aDatagramWithACodePointGoesAndKeepsItsMark() =
        onEachWildcard { hearer, speaker, at ->
            assertSame(RecordOutcome.Sent, speaker.say(at, SendOptions.Plain.dscp(Dscp(46)).mark(SendMark.Ect1)))
            hearer.await()
            if (hearer.tells(LinkTells.Mark)) assertSame(Ecn.Ect1, hearer.inbox.mark(0))
        }

    @Test
    fun aSourceThatIsHonouredIsWhoTheDatagramComesFrom() =
        onEachWildcard { hearer, speaker, at ->
            if (!hearer.honours(LinkHonours.Source)) return@onEachWildcard
            // The wildcard link answers from the address it is told to, and the peer hears it from there.
            hearer.say(speaker.local, from = at)
            speaker.await()
            assertEquals(at, speaker.inbox.peer(0))
        }

    @Test
    fun aViaThatIsHonouredRefusesAnInterfaceThatIsNotThereForThatDatagramAlone() =
        onEachWildcard { hearer, speaker, at ->
            if (!speaker.honours(LinkHonours.Via)) return@onEachWildcard
            val refused = speaker.say(at, SendOptions.Plain.via(Via.of(InterfaceIndex(0x7FFF_FFF0L))))
            assertSame(DatagramRefusal.PeerRefusal.Unreachable.Interface, assertIs<RecordOutcome.Refused>(refused).reason)
            assertSame(RecordOutcome.Sent, speaker.say(at))
            hearer.await()
        }

    /** A datagram the loopback cannot carry in one piece: refused or sent as each asks, where the link says that it varies. */
    @Test
    fun fragmentationVariesPerDatagramOnlyWhereTheLinkSaysSo() {
        val four = rig(LinkBind.At(loopback4()))
        assertEquals(false, four.honours(LinkHonours.Fragmentation), "no system varies it for IPv4")
        onIpv6(engine) { fragmentationVariesForIpv6() }
    }

    private fun fragmentationVariesForIpv6() {
        val hearer = rig(LinkBind.At(loopback6()), slotBytes = BIG)
        val speaker = rig(LinkBind.At(loopback6()), slotBytes = BIG)
        if (!speaker.honours(LinkHonours.Fragmentation)) return
        val whole = speaker.say(hearer.local, SendOptions.Plain.fragmentation(SendFragmentation.Forbidden), bytes = BIG)
        assertIs<DatagramRefusal.PeerRefusal.TooLarge>(assertIs<RecordOutcome.Refused>(whole).reason)
        assertSame(RecordOutcome.Sent, speaker.say(hearer.local, SendOptions.Plain.fragmentation(SendFragmentation.Allowed), bytes = BIG))
        hearer.await()
        assertEquals(BIG, hearer.inbox.length(0))
    }

    @Test
    fun theFamiliesALinkSaysItTakesAreTheOnesItHears() =
        onEachWildcard { hearer, speaker, at ->
            val families = hearer.link.info[LinkFacts.Families]
            assertNotEquals(LinkFamilies.Unsaid, families)
            assertEquals(
                true,
                families == LinkFamilies.Both || families == if (at.family == PeerFamily.V4) LinkFamilies.V4 else LinkFamilies.V6,
            )
            speaker.say(at)
            hearer.await()
        }

    /**
     * A wildcard link answers each peer from the address it was spoken to on. When that address leaves the host, the datagram from it is refused,
     * and the link goes on for every other peer.
     */
    @Test
    fun aDatagramFromAnAddressThisHostDoesNotHaveIsRefusedAloneAndTheLinkGoesOn() {
        goesOnAfterASourceThatIsGone(WildcardStack.V4, loopback4(), PeerKey.v4(0, 0xC0000209L))
        onIpv6(engine) { goesOnAfterASourceThatIsGone(WildcardStack.Dual, loopback6(), PeerKey.v6(0, 0x2001_0DB8_0000_0000L, 9L)) }
    }

    private fun goesOnAfterASourceThatIsGone(
        stack: WildcardStack,
        at: PeerKey,
        gone: PeerKey,
    ) {
        val server = rig(LinkBind.Wildcard.of(stack))
        if (!server.honours(LinkHonours.Source)) return
        val hearer = rig(LinkBind.At(at))
        val refused = assertIs<RecordOutcome.Refused>(server.say(hearer.local, from = gone), "from $gone")
        assertSame(DatagramRefusal.PeerRefusal.Unreachable.Interface, refused.reason, "from $gone")
        assertSame(RecordOutcome.Sent, server.say(hearer.local, from = at), "from an address it has")
        hearer.await()
    }

    @Test
    fun aWildcardOfIpv6AloneLeavesTheIpv4HalfOfItsPortToAnotherOrIsRefusedByName() = onIpv6(engine) { ipv6Alone() }

    private fun ipv6Alone() {
        val asked = engine.open(LinkSpec.of(LinkBind.Wildcard.of(WildcardStack.V6), NetworkBinding.DefaultRoute)).alsoClosed()
        if (asked is Opened.Refused) {
            assertSame(DatagramRefusal.Address.DualStackOnly, asked.refusal)
            return
        }
        val (six, four) =
            onAPortNoSystemHandsOut { port ->
                rigUnlessHeld(LinkBind.Wildcard.of(WildcardStack.V6).withPort(port))?.let { six ->
                    val four = rigUnlessHeld(LinkBind.Wildcard.of(WildcardStack.V4).withPort(port))
                    if (four == null) six.also { rigs -= it }.close()
                    four?.let { six to it }
                }
            }
        assertSame(LinkFamilies.V6, six.link.info[LinkFacts.Families])
        val speaker = rig(LinkBind.At(loopback4()))
        speaker.say(loopback4(four.local.port))
        four.await()
        assertEquals(speaker.local, four.inbox.peer(0))
    }

    @Test
    fun aDualStackWildcardOnANamedPortHearsBothFamiliesThere() {
        val (port, both) =
            onAPortNoSystemHandsOut { port -> rigUnlessHeld(LinkBind.Wildcard.of(WildcardStack.Dual).withPort(port))?.let { port to it } }
        assertEquals(port, both.local.port)
        val four = rig(LinkBind.At(loopback4()))
        four.say(loopback4(port))
        both.await()
        assertEquals(four.local, both.inbox.peer(0))
        both.inbox.release()
        onIpv6(engine) {
            val six = rig(LinkBind.At(loopback6()))
            six.say(loopback6(port))
            both.await()
            assertEquals(six.local, both.inbox.peer(0))
        }
    }

    @Test
    fun aDualStackWildcardOnAPortWhoseIpv4HalfIsHeldIsRefusedAsInUse() {
        val held = rig(LinkBind.Wildcard.of(WildcardStack.V4))
        val asked =
            engine.open(
                LinkSpec.of(LinkBind.Wildcard.of(WildcardStack.Dual).withPort(held.local.port), NetworkBinding.DefaultRoute),
            )
        assertSame(DatagramRefusal.Address.InUse, assertIs<Opened.Refused>(asked.alsoClosed()).refusal)
    }

    private companion object {
        /** Above any loopback's MTU less the headers, below what a UDP datagram carries. */
        const val BIG = 65_500
    }
}
