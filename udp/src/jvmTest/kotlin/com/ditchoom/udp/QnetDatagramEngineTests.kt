@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, InternalSocketApi::class, InternalQnetApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.EcnMark
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.transport.InterfaceKind
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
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

    // qnet reads a mark when the socket asked the kernel for it, and no binding call sets that: every mark is "cannot say".
    override fun reportedMark(sent: EcnMark): EcnMark = EcnMark.Unknown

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

    override fun reportedMark(sent: EcnMark): EcnMark = EcnMark.Unknown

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

    override fun reportedMark(sent: EcnMark): EcnMark = EcnMark.Unknown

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

    override fun reportedMark(sent: EcnMark): EcnMark = EcnMark.Unknown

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
internal class QnetEarlyRefusalTests : EarlyRefusalGivenContract() {
    override val engine = nativeEngine()
}

/** Which bindings qnet opens a socket on: the default route and an Android network handle; an interface or a kind it cannot pin to. */
internal class QnetPinBindingTests {
    @Test
    fun theDefaultRouteAndAHandleArePinnableAndOnlyAHandleNamesANetwork() {
        assertTrue(pinnableByQnet(NetworkBinding.DefaultRoute))
        assertEquals(0L, networkHandleOf(NetworkBinding.DefaultRoute))
        assertTrue(pinnableByQnet(NetworkBinding.Handle(HANDLE)))
        assertEquals(HANDLE, networkHandleOf(NetworkBinding.Handle(HANDLE)))
    }

    @Test
    fun anInterfaceAndAKindAreNotPinnable() {
        assertEquals(false, pinnableByQnet(NetworkBinding.Interface(1)))
        assertEquals(false, pinnableByQnet(NetworkBinding.Kind(InterfaceKind.Wifi)))
    }

    private companion object {
        const val HANDLE = 0x1_0000_0064L
    }
}
