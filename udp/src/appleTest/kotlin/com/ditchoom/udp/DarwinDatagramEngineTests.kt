@file:OptIn(ExperimentalNativeApi::class, InternalIoApi::class, InternalDatagramLoopApi::class, InternalSocketApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.RoomWake
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlin.experimental.ExperimentalNativeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What every Darwin test of the engine shares: the contract every engine meets, with Darwin's marks and waits. */
internal abstract class DarwinContract : SocketLinkContract() {
    override val engine = DarwinDatagramEngine(BufferFactory.deterministic())

    // Darwin's engine does not ask the kernel for the TOS, and a Network.framework connection has none to give: every mark is "cannot say".
    override fun reportedMark(sent: Ecn): Ecn = sent

    override fun assertWaits(link: DatagramLink) {
        assertIs<LinkWaits.Readiness>(link.waits)
        assertTrue((link.waits as LinkWaits.Readiness).fd >= 0)
    }
}

/** The contract at one datagram per call. */
internal class DarwinDatagramEngineTests : DarwinContract() {
    @Test
    fun anAnyPeerLinkSaysOneDatagramPerCallAndTheEpochOfAFreshLinkIsTheFirst() =
        tidy {
            val a = rig()
            assertIs<SendBatching.OneByOne>(a.link.capability.send)
            assertIs<ReceiveBatching.OneByOne>(a.link.capability.receive)
            assertEquals(PathEpoch.First, a.link.pathEpoch)
        }
}

/** The same contract asked for several datagrams per call: Darwin's batched calls are off, so the link still says one. */
internal class DarwinMultiDatagramEngineTests : DarwinContract() {
    override val batching = UdpBatching.WithoutSegments

    @Test
    fun aLinkAskedForSeveralPerCallStillSaysOne() =
        tidy {
            val a = rig()
            assertIs<SendBatching.OneByOne>(a.link.capability.send)
            assertIs<ReceiveBatching.OneByOne>(a.link.capability.receive)
        }
}

/** The same contract asked for the newest batching: it is still one datagram per call on Darwin. */
internal class DarwinNewestDatagramEngineTests : DarwinContract() {
    override val batching = UdpBatching.Newest

    @Test
    fun aLinkAskedForTheNewestStillSaysOne() =
        tidy {
            val a = rig()
            assertIs<SendBatching.OneByOne>(a.link.capability.send)
            assertIs<ReceiveBatching.OneByOne>(a.link.capability.receive)
        }
}

/** A socket of one peer is a Network.framework connection: it calls back, and says what it can batch. */
internal class DarwinConnectedLinkTests : DarwinContract() {
    @Test
    fun aConnectedLinkCallsBackAndSaysWhatItBatchesAndHowItWakesTheLoop() =
        tidy {
            val b = rig()
            val a = rig(peering = Peering.OnePeer(b.local))
            assertIs<LinkWaits.Callbacks>(a.link.waits)
            assertIs<SendBatching.Multi>(a.link.capability.send)
            assertIs<ReceiveBatching.Multi>(a.link.capability.receive)
            assertSame(RoomWake.Signalled, a.link.roomWake)
            assertEquals(PathEpoch.First, a.link.pathEpoch)
            assertTrue(a.local.port != 0, "the connection's path chose a port: ${a.local}")
        }

    /** A loop's thread may ask for a connection: it is answered at once, and woken when the connection is ready. */
    @Test
    fun aConnectionAskedForWithoutWaitingIsArrivingAndWakesItsOwnerOnceItIsReady() =
        runBlocking {
            val peer = assertIs<Opened.Link>(engine.open(LinkSpec.of(loopback(), NetworkBinding.DefaultRoute)))
            val spec = LinkSpec.of(loopback(), NetworkBinding.DefaultRoute).withPeering(Peering.OnePeer(peer.local))
            val making = assertIs<Opening.Arriving>(engine.openWithoutWaiting(spec)).making
            val news = Channel<Unit>(Channel.CONFLATED)
            assertIs<LinkWaits.Callbacks>(making.waits).wake.install { news.trySend(Unit) }
            var now = making.settle()
            while (now is Opening.Arriving) {
                news.receive()
                now = making.settle()
            }
            val made = assertIs<Opened.Link>(assertIs<Opening.Settled>(now).opened)
            assertTrue(made.local.port != 0)
            made.link.close()
            peer.link.close()
            Unit
        }

    /**
     * An address of this host's named with any port is the one the connection leaves from, though its path would have taken another. A
     * simulator's Network.framework passes over the address it is given, as it passes over a port: there is no link then, never one from
     * another address.
     */
    @Test
    fun aConnectedLinkLeavesFromTheAddressItWasAskedFor() =
        tidy {
            val peer = rig(PeerKey.v6(0, 0L, 0L))
            val linkLocal = PeerKey.v6(0, LINK_LOCAL, 1L, LOOPBACK_INTERFACE)
            val to = PeerKey.v6(peer.local.port, 0L, 1L)
            val opened = engine.open(LinkSpec.of(LinkBind.At(linkLocal), NetworkBinding.DefaultRoute).withPeering(Peering.OnePeer(to)))
            if (Platform.osFamily == OsFamily.MACOSX) {
                val made = assertIs<Opened.Link>(opened)
                assertEquals(LINK_LOCAL, made.local.hi, "${made.local}")
                made.link.close()
            } else {
                assertSame(DatagramRefusal.LinkRefusal.Broken.Unsupported, assertIs<Opened.Refused>(opened).refusal)
            }
        }

    /** Its path's own address, asked for by name, is one that every system's connection leaves from. */
    @Test
    fun aConnectedLinkAskedForItsPathsOwnAddressIsMade() =
        tidy {
            val peer = rig(PeerKey.v6(0, 0L, 0L))
            val to = PeerKey.v6(peer.local.port, 0L, 1L)
            val spec = LinkSpec.of(LinkBind.At(PeerKey.v6(0, 0L, 1L)), NetworkBinding.DefaultRoute).withPeering(Peering.OnePeer(to))
            val made = assertIs<Opened.Link>(engine.open(spec))
            assertTrue(made.local.hi == 0L && made.local.lo == 1L, "${made.local}")
            made.link.close()
        }

    @Test
    fun aConnectionThatLeavesFromAnotherAddressThanItWasAskedToIsNotTheOneAskedFor() {
        val asked = LeavesFrom.One(PeerKey.v6(0, LINK_LOCAL, 1L, LOOPBACK_INTERFACE))
        assertTrue(asked.isMetBy(PeerKey.v6(4433, LINK_LOCAL, 1L, LOOPBACK_INTERFACE)))
        assertFalse(asked.isMetBy(PeerKey.v6(4433, 0L, 1L)), "another address")
        assertFalse(asked.isMetBy(PeerKey.v6(4433, LINK_LOCAL, 2L, LOOPBACK_INTERFACE)), "another address of the same prefix")
        assertFalse(asked.isMetBy(PeerKey.v6(4433, LINK_LOCAL, 1L, LOOPBACK_INTERFACE + 1)), "the same address of another interface")
        assertFalse(LeavesFrom.One(PeerKey.v4(0, 1L)).isMetBy(PeerKey.v6(4433, 0L, 1L)), "the same digits of the other family")
        assertTrue(LeavesFrom.ItsPaths.isMetBy(PeerKey.v6(4433, 0L, 1L)))
    }

    /** One no interface holds, or of the other family, is refused at once, as a socket's bind refuses it: never another address in its place. */
    @Test
    fun aConnectedLinkIsRefusedAnAddressThisHostDoesNotHold() =
        tidy {
            val b = rig()
            for (from in listOf(PeerKey.v4(0, NOT_HELD), PeerKey.v6(0, 0L, 1L))) {
                val spec = LinkSpec.of(LinkBind.At(from), NetworkBinding.DefaultRoute).withPeering(Peering.OnePeer(b.local))
                assertSame(DatagramRefusal.Address.Unavailable, assertIs<Opened.Refused>(engine.open(spec)).refusal, "$from")
            }
        }

    private companion object {
        /** fe80::, of which every Darwin's loopback interface, its first one, holds ::1. */
        const val LINK_LOCAL = -0x180_0000_0000_0000L
        const val LOOPBACK_INTERFACE = 1

        /** 192.0.2.1, of the block for documentation. */
        const val NOT_HELD = 0xC000_0201L
    }

    /** One given up before it was ready is refused afterwards, never a link. */
    @Test
    fun aConnectionGivenUpWhileItIsMadeIsNoLink() {
        val spec = LinkSpec.of(loopback(), NetworkBinding.DefaultRoute).withPeering(Peering.OnePeer(PeerKey.v4(9, 0x7F000001L)))
        val making = assertIs<Opening.Arriving>(engine.openWithoutWaiting(spec)).making
        making.abandon()
        assertIs<Opened.Refused>(assertIs<Opening.Settled>(making.settle()).opened)
    }

    private fun loopback(): LinkBind = LinkBind.At(PeerKey.v4(0, 0x7F000001L))

    @Test
    fun aPathUpdateThatChangesTheRouteIsANewEpochAndOneThatChangesNothingIsNot() =
        tidy {
            val b = rig()
            val a = rig(peering = Peering.OnePeer(b.local))
            val link = a.link as NwDatagramLink
            val wifi = (1L shl 32) or 12L
            val cellular = (1L shl 32) or 17L
            // Network.framework may report the loopback path itself at any moment, so only what holds for any order is asserted.
            link.pathChanged(wifi)
            link.pathChanged(cellular)
            val second = link.pathEpoch
            assertTrue(second != PathEpoch.First, "a route change left the epoch at $second")
            link.pathChanged(cellular)
            assertEquals(second, link.pathEpoch)
            // Read again on the new epoch, from the path the connection has now: never a value left over from before the change.
            assertEquals(payloadLimitOf(link.localAddress()), link.maxPayload(PeerKey.Unknown))
        }

    @Test
    fun aConnectedLinkAnyPeerCannotBeAskedFor() =
        tidy {
            val refused = engine.open(spec(loopback4(0), peering = Peering.OnePeer(PeerKey.Unknown)))
            assertSame(DatagramRefusal.Address.Unavailable, (refused as Opened.Refused).refusal)
        }

    @Test
    fun aConnectedLinkThatChoosesALocalPortIsRefusedForNetworkFrameworkChoosesIt() =
        tidy {
            val b = rig()
            val refused = engine.open(spec(loopback4(40_000), peering = Peering.OnePeer(b.local)))
            assertSame(DatagramRefusal.LinkRefusal.Broken.Unsupported, (refused as Opened.Refused).refusal)
        }
}

/** A Network.framework connection keeps a peer's answer until it ends: a connected link is taken every datagram and refused none. */
internal class DarwinNoEarlyRefusalTests : EarlyRefusalContract() {
    override val engine = DarwinDatagramEngine(BufferFactory.deterministic())
}

/** The contract of a packet link of one's own, run on the Darwin engine's links. */
internal class DarwinDatagramLinkContractTests : UdpLinkContract() {
    override val engine = DarwinDatagramEngine(BufferFactory.deterministic())
}
