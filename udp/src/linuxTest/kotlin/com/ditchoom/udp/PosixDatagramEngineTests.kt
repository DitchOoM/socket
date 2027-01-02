@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, InternalSocketApi::class, ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.transport.InternalSocketApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The epoll engine on real loopback sockets, one datagram per call: the contract every engine meets. */
internal class PosixDatagramEngineTests : SocketLinkContract() {
    override val engine = PosixDatagramEngine(BufferFactory.deterministic())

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
            assertEquals(com.ditchoom.io.datagram.PathEpoch.First, a.link.pathEpoch)
        }
}

/** The same contract with several datagrams per call (`sendmmsg`, `recvmmsg`), and with what the kernel offers beyond that. */
internal class EpollMultiDatagramEngineTests : SocketLinkContract() {
    override val engine = PosixDatagramEngine(BufferFactory.deterministic())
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

internal class EpollNewestDatagramEngineTests : SocketLinkContract() {
    override val engine = PosixDatagramEngine(BufferFactory.deterministic())
    override val batching = UdpBatching.Newest

    override fun reportedMark(sent: Ecn): Ecn = sent

    override fun assertWaits(link: DatagramLink) {
        assertIs<LinkWaits.Readiness>(link.waits)
    }

    @Test
    fun aLinkAskedForTheNewestSaysWhatTheKernelOffers() =
        tidy {
            val a = rig()
            val kernel = KernelOffers.probe()
            when (val send = a.link.capability.send) {
                is SendBatching.Segmented -> assertTrue(kernel.segments, "the link says segments the kernel does not offer")
                is SendBatching.Multi -> assertTrue(!kernel.segments, "the kernel offers UDP_SEGMENT and the link does not use it")
                SendBatching.OneByOne -> error("a Linux kernel has sendmmsg")
            }
            when (a.link.capability.receive) {
                is ReceiveBatching.Coalesced -> assertTrue(kernel.coalesce, "the link says GRO the kernel does not offer")
                is ReceiveBatching.Multi -> assertTrue(!kernel.coalesce, "the kernel offers UDP_GRO and the link does not use it")
                ReceiveBatching.OneByOne -> error("a Linux kernel has recvmmsg")
            }
        }
}

/** The epoll engine's socket reports a peer's answer, and a later send is refused. */
internal class PosixEarlyRefusalTests : EarlyRefusalContract() {
    override val engine = PosixDatagramEngine(BufferFactory.deterministic())
}

/** The contract of a packet link of one's own, run on the posix engine's links. */
internal class PosixDatagramLinkContractTests : UdpLinkContract() {
    override val engine = PosixDatagramEngine(BufferFactory.deterministic())
}
