@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, InternalSocketApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.EcnMark
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.RoomWake
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.transport.InternalSocketApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What every Darwin test of the engine shares: the contract every engine meets, with Darwin's marks and waits. */
internal abstract class DarwinContract : SocketLinkContract() {
    override val engine = DarwinDatagramEngine(BufferFactory.deterministic())

    // Darwin's engine does not ask the kernel for the TOS, and a Network.framework connection has none to give: every mark is "cannot say".
    override fun reportedMark(sent: EcnMark): EcnMark = EcnMark.Unknown

    override fun assertWaits(link: DatagramLink) {
        assertIs<LinkWaits.Readiness>(link.waits)
        assertTrue((link.waits as LinkWaits.Readiness).fd >= 0)
    }

    // A POSIX socket's kernel reports the ICMP error on a later send; a Network.framework connection reports it only when it ends.
    override fun deadPeerReport(link: DatagramLink): DeadPeerReport =
        when (link.waits) {
            is LinkWaits.Callbacks -> DeadPeerReport.OnlyWhenTheLinkEnds
            is LinkWaits.Readiness, is LinkWaits.Channel, is LinkWaits.Completions -> DeadPeerReport.RefusedOnALaterSend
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
            val a = rig(peering = Peering.Connected(b.local))
            assertIs<LinkWaits.Callbacks>(a.link.waits)
            assertIs<SendBatching.Multi>(a.link.capability.send)
            assertIs<ReceiveBatching.Multi>(a.link.capability.receive)
            assertSame(RoomWake.Signalled, a.link.roomWake)
            assertEquals(PathEpoch.First, a.link.pathEpoch)
            assertTrue(a.local.port != 0, "the connection's path chose a port: ${a.local}")
        }

    @Test
    fun aConnectedLinkAnyPeerCannotBeAskedFor() =
        tidy {
            val refused = engine.open(spec(loopback4(0), peering = Peering.Connected(PeerKey.Unknown)))
            assertSame(DatagramRefusal.Address.Unavailable, (refused as Opened.Refused).refusal)
        }

    @Test
    fun aConnectedLinkThatChoosesALocalPortIsRefusedForNetworkFrameworkChoosesIt() =
        tidy {
            val b = rig()
            val refused = engine.open(spec(loopback4(40_000), peering = Peering.Connected(b.local)))
            assertSame(DatagramRefusal.Unsupported, (refused as Opened.Refused).refusal)
        }
}
