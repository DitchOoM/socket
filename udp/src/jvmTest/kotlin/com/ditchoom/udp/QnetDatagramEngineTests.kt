@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, InternalSocketApi::class, InternalQnetApi::class)

package com.ditchoom.udp

import com.ditchoom.address.InterfaceKind
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val hostIsMac = System.getProperty("os.name").lowercase().contains("mac")

private fun nativeEngine() = QnetDatagramEngine(qnetCallsOfThisRuntime(), BufferFactory.deterministic())

/** qnet's engine on real loopback sockets, one datagram per call: the contract every engine meets. */
internal class QnetDatagramEngineTests : SocketLinkContract() {
    override val engine = nativeEngine()

    override fun reportedMark(sent: Ecn): Ecn = sent

    override fun assertWaits(link: DatagramLink) {
        assertIs<LinkWaits.Readiness>(link.waits)
        assertTrue((link.waits as LinkWaits.Readiness).fd >= 0)
    }

    @Test
    fun aLinkOfOneDatagramPerCallSaysSoAndTheEpochOfAFreshLinkIsTheFirst() =
        tidy {
            val a = rig()
            assertIs<SendBatching.OneByOne>(a.link.capability.send)
            assertIs<ReceiveBatching.OneByOne>(a.link.capability.receive)
            assertEquals(PathEpoch.First, a.link.pathEpoch)
        }
}

/** The same contract with several datagrams per call, and with what the kernel offers beyond that. */
internal class QnetMultiDatagramEngineTests : SocketLinkContract() {
    override val engine = nativeEngine()
    override val batching = UdpBatching.WithoutSegments

    override fun reportedMark(sent: Ecn): Ecn = sent

    override fun assertWaits(link: DatagramLink) {
        assertIs<LinkWaits.Readiness>(link.waits)
    }

    @Test
    fun aLinkAskedForSeveralPerCallSaysSeveralAndNeverSegments() =
        tidy {
            val a = rig()
            assertIs<SendBatching.Multi>(a.link.capability.send)
            assertIs<ReceiveBatching.Multi>(a.link.capability.receive)
        }
}

/** The same contract at the newest batching the kernel offers. */
internal class QnetNewestDatagramEngineTests : SocketLinkContract() {
    override val engine = nativeEngine()
    override val batching = UdpBatching.Newest

    override fun reportedMark(sent: Ecn): Ecn = sent

    override fun assertWaits(link: DatagramLink) {
        assertIs<LinkWaits.Readiness>(link.waits)
    }

    @Test
    fun aLinkAskedForTheNewestBatchesInOneCallWhereverTheKernelHasABatchedCall() =
        tidy {
            val a = rig()
            // Linux and Android have sendmmsg and recvmmsg; macOS has sendmsg_x and recvmsg_x (private, so used here as Newest allows).
            assertTrue(a.link.capability.send !is SendBatching.OneByOne, "the kernel has a batched send")
            assertTrue(a.link.capability.receive !is ReceiveBatching.OneByOne, "the kernel has a batched receive")
            if (!hostIsMac) assertTrue(a.link.capability.send is SendBatching.Segmented || a.link.capability.send is SendBatching.Multi)
        }
}

/** A spec that allows public calls only never rides a call outside the platform's public SDK. */
internal class QnetPublicCallsOnlyEngineTests : SocketLinkContract() {
    override val engine = nativeEngine()
    override val batching = UdpBatching.PublicCallsOnly

    override fun reportedMark(sent: Ecn): Ecn = sent

    override fun assertWaits(link: DatagramLink) {
        assertIs<LinkWaits.Readiness>(link.waits)
    }

    @Test
    fun macosSendsAndReceivesOneDatagramPerCallWhenOnlyPublicCallsAreAllowed() =
        tidy {
            if (!hostIsMac) return@tidy
            val a = rig()
            assertIs<SendBatching.OneByOne>(a.link.capability.send)
            assertIs<ReceiveBatching.OneByOne>(a.link.capability.receive)
        }
}

/** qnet's socket reports a peer's answer, and a later send is refused. */
internal class QnetEarlyRefusalTests : EarlyRefusalContract() {
    override val engine = nativeEngine()
}

/** Which bindings qnet opens a socket on: the default route, and what names a network to this runtime. */
internal class QnetPinBindingTests {
    @Test
    fun theDefaultRouteIsNoNetwork() {
        assertTrue(pinnableByQnet(NetworkBinding.DefaultRoute))
        assertEquals(0L, networkHandleOf(NetworkBinding.DefaultRoute))
    }

    /** A handle read as an index, or an index as a handle, would name another network. */
    @Test
    fun aHandleNamesANetworkOnAndroidAloneAndAnInterfaceOnADesktopAlone() {
        val handle = onNetwork(NetworkPin.Handle(HANDLE))
        val card = onNetwork(NetworkPin.Interface(7))
        val kind = onNetwork(NetworkPin.Kind(InterfaceKind.Wifi))
        assertEquals(listOf(true, false, false), listOf(handle, card, kind).map { pinnableByQnet(it, NetworksAre.Handles) })
        assertEquals(listOf(false, true, false), listOf(handle, card, kind).map { pinnableByQnet(it, NetworksAre.Interfaces) })
        assertEquals(listOf(HANDLE, 7L), listOf(handle, card).map { networkHandleOf(it) })
    }

    private companion object {
        const val HANDLE = 0x1_0000_0064L
    }
}

/** The contract of a packet link of one's own, run on qnet's links (the loop waits on their descriptor). */
internal class QnetDatagramLinkContractTests : UdpLinkContract() {
    override val engine = nativeEngine()
}
