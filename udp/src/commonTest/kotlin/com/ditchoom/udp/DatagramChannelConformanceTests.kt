package com.ditchoom.udp

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.io.datagram.DatagramCloseReason
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.io.datagram.LocalAddress
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The datagram trichotomy **conformance contract** — what every
 * datagram channel must satisfy, against the in-memory [MemoryDatagramNetwork]. Control-plane
 * assertions are **capability-gated**: they run only when the endpoint advertises the capability, and
 * the absent-capability cases assert honest degradation to sentinels (§7.2).
 */
@OptIn(ExperimentalDatagramApi::class)
class DatagramChannelConformanceTests {
    private val addrA = SocketAddress(IpAddress("10.0.0.1"), Port(1111))
    private val addrB = SocketAddress(IpAddress("10.0.0.2"), Port(2222))
    private val addrC = SocketAddress(IpAddress("10.0.0.3"), Port(3333))

    private fun payload(text: String): ReadBuffer = BufferFactory.Default.wrap(text.encodeToByteArray())

    private fun CopiedReceive.text(): String {
        val d = assertIs<CopiedReceive.Received>(this).datagram
        return d.payload.readByteArray(d.payload.remaining()).decodeToString()
    }

    // ---- shape: pre-framed, addressed, unreliable ----

    @Test
    fun receivePreservesDatagramBoundaries() =
        runTest {
            val net = MemoryDatagramNetwork()
            val a = net.bind(addrA)
            val b = net.bind(addrB)
            b.send(payload("one"), to = addrA)
            b.send(payload("two"), to = addrA)
            // Two sends → two whole datagrams, never concatenated into "onetwo".
            assertEquals("one", a.receiveCopied().text())
            assertEquals("two", a.receiveCopied().text())
        }

    @Test
    fun unconnectedReceiveCarriesPerPacketPeer() =
        runTest {
            val net = MemoryDatagramNetwork()
            val a = net.bind(addrA)
            net.bind(addrB).send(payload("hi"), to = addrA)
            val d = assertIs<CopiedReceive.Received>(a.receiveCopied()).datagram
            assertEquals(addrB, d.peer)
        }

    @Test
    fun unconnectedSendRoutesByDestination() =
        runTest {
            val net = MemoryDatagramNetwork()
            val a = net.bind(addrA)
            val b = net.bind(addrB)
            val c = net.bind(addrC)
            a.send(payload("toB"), to = addrB)
            a.send(payload("toC"), to = addrC)
            assertEquals("toB", b.receiveCopied().text())
            assertEquals("toC", c.receiveCopied().text())
        }

    @Test
    fun datagramToUnboundDestinationIsDropped() =
        runTest {
            val net = MemoryDatagramNetwork()
            val a = net.bind(addrA)
            // Nothing bound at addrC — unreliable drop, must not throw.
            a.send(payload("void"), to = addrC)
        }

    @Test
    fun connectedSendUsesFixedPeerBothDirections() =
        runTest {
            val net = MemoryDatagramNetwork()
            val (a, b) = net.connectedPair(addrA, addrB)
            a.send(payload("ping"))
            val atB = assertIs<CopiedReceive.Received>(b.receiveCopied()).datagram
            assertEquals("ping", atB.payload.readByteArray(atB.payload.remaining()).decodeToString())
            assertEquals(addrA, atB.peer)

            b.send(payload("pong"))
            val atA = assertIs<CopiedReceive.Received>(a.receiveCopied()).datagram
            assertEquals(addrB, atA.peer)
        }

    @Test
    fun connectedChannelExposesFixedPeerAndStampsItOnEveryDatagram() =
        runTest {
            val net = MemoryDatagramNetwork()
            val (a, b) = net.connectedPair(addrA, addrB)
            // The peer is a non-null type-level fact, hoisted onto the connected refinement.
            assertEquals(addrB, a.peer)
            assertEquals(addrA, b.peer)
            repeat(2) { a.send(payload("n$it")) }
            repeat(2) {
                val d = assertIs<CopiedReceive.Received>(b.receiveCopied()).datagram
                // Every received Datagram.peer on a connected source equals the channel's fixed peer.
                assertEquals(b.peer, d.peer)
            }
            // The memory pair knows its local endpoint — a known, typed LocalAddress.
            assertEquals(LocalAddress.of(addrA), a.localAddress)
            assertEquals(LocalAddress.of(addrB), b.localAddress)
        }

    @Test
    fun addressedLocalAddressIsBoundAddressWithNoUnwrap() =
        runTest {
            val net = MemoryDatagramNetwork()
            // Non-null by construction: what ICE local-candidate gathering reads, no unwrap needed.
            val bound: SocketAddress = net.bind(addrA).localAddress
            assertEquals(addrA, bound)
        }

    // ---- lifecycle ----

    @Test
    fun closeMakesReceiveReturnClosedAndIsOpenFalse() =
        runTest {
            val net = MemoryDatagramNetwork()
            val a = net.bind(addrA)
            assertTrue(a.isOpen)
            a.close()
            assertFalse(a.isOpen)
            assertIs<CopiedReceive.Closed>(a.receiveCopied())
        }

    @Test
    fun sendAfterCloseThrows() =
        runTest {
            val net = MemoryDatagramNetwork()
            val a = net.bind(addrA)
            a.close()
            assertFailsWith<IllegalStateException> { a.send(payload("x"), to = addrB) }
        }

    @Test
    fun closedReasonDefaultsToNormal() {
        // A bare Closed() carries the shared typed Normal arm — never null, never untyped.
        assertSame(DatagramCloseReason.Normal, CopiedReceive.Closed().reason)
    }

    @Test
    fun closeWithTypedReasonPropagatesToReceive() =
        runTest {
            val net = MemoryDatagramNetwork()
            val a = net.bind(addrA)
            a.close(DatagramCloseReason.OsError(-9))
            val r = a.receiveCopied()
            assertEquals(DatagramCloseReason.OsError(-9), assertIs<CopiedReceive.Closed>(r).reason)
        }

    @Test
    fun closeReasonIsDownstreamExtensibleViaSupertyping() =
        runTest {
            // The whole reason DatagramCloseReason is an open interface, not sealed: a transport
            // module this one cannot import (quic's QuicError) participates by supertyping
            // and its consumers downcast with `as?`. FakeTransportError stands in for that module.
            val net = MemoryDatagramNetwork()
            val a = net.bind(addrA)
            a.close(FakeTransportError)
            val reason = assertIs<CopiedReceive.Closed>(a.receiveCopied()).reason
            assertSame(FakeTransportError, reason as? FakeTransportError)
            assertNull(reason as? DatagramCloseReason.OsError)
        }

    @Test
    fun ecnPreferenceStampsExactlyTheWireCodepointsAndGatesOsDefault() {
        // The four stamping entries mirror Ecn's frozen RFC 3168 codepoints; OsDefault has nothing
        // to stamp, and asking is a caller bug surfaced eagerly (same contract as HopLimit.value).
        assertEquals(Ecn.NotEct.codepoint, EcnPreference.NotEct.codepoint)
        assertEquals(Ecn.Ect1.codepoint, EcnPreference.Ect1.codepoint)
        assertEquals(Ecn.Ect0.codepoint, EcnPreference.Ect0.codepoint)
        assertEquals(Ecn.Ce.codepoint, EcnPreference.Ce.codepoint)
        assertFailsWith<IllegalStateException> { EcnPreference.OsDefault.codepoint }
    }

    @Test
    fun hopLimitRejectsOutOfRangeAndFoldsUnknownToItsOwnBranch() {
        // The typed absent state's contract: of() only admits a real octet, and Unknown takes the fold's
        // unknown branch — there is no accessor to read a -1 through.
        assertFailsWith<IllegalArgumentException> { HopLimit.of(-1) }
        assertFailsWith<IllegalArgumentException> { HopLimit.of(256) }
        assertEquals(0, HopLimit.of(0).fold(known = { it }, unknown = { -1 }))
        assertEquals(255, HopLimit.of(255).fold(known = { it }, unknown = { -1 }))
        assertEquals(-1, HopLimit.Unknown.fold(known = { it }, unknown = { -1 }))
    }

    @Test
    fun localAddressFoldsToExactlyOneOfItsTwoStates() {
        assertEquals("unknown", LocalAddress.Unknown.fold(known = { "known" }, unknown = { "unknown" }))
        assertEquals(addrA, LocalAddress.of(addrA).fold(known = { it }, unknown = { error("a known address folds to known") }))
    }

    @Test
    fun sendDoesNotConsumeCallerBuffer() =
        runTest {
            val net = MemoryDatagramNetwork()
            val a = net.bind(addrA)
            val b = net.bind(addrB)
            val buf = payload("keep")
            val before = buf.remaining()
            a.send(buf, to = addrB)
            assertEquals(before, buf.remaining(), "send must not consume the caller's payload buffer")
            assertEquals("keep", b.receiveCopied().text())
        }

    @Test
    fun maxWritableSizeIsPositive() =
        runTest {
            val net = MemoryDatagramNetwork()
            assertTrue(net.bind(addrA).maxWritableSize > ByteCount.ZERO)
        }

    // ---- control plane (capability-gated §7.2) ----

    @Test
    fun controlPlaneRoundTripsWhenAdvertised() =
        runTest {
            val net = MemoryDatagramNetwork(FullMemoryCapabilities)
            val a = net.bind(addrA)
            val b = net.bind(addrB)
            val opts =
                DatagramSendOptions(
                    ecn = EcnPreference.Ect0,
                    hopLimit = HopLimitPreference.Hops(55),
                    source = SourceAddress.From(addrB),
                )
            b.send(payload("cp"), to = addrA, options = opts)
            val d = assertIs<CopiedReceive.Received>(a.receiveCopied()).datagram

            if ((net.capabilities[DatagramCapability.EcnSend] == Support.Present) &&
                (net.capabilities[DatagramCapability.EcnReceive] == Support.Present)
            ) {
                assertEquals(Ecn.Ect0, d.ecn)
            }
            if ((net.capabilities[DatagramCapability.HopLimitSend] == Support.Present) &&
                (net.capabilities[DatagramCapability.HopLimitReceive] == Support.Present)
            ) {
                assertEquals(HopLimit.of(55), d.hopLimit)
            }
            if ((net.capabilities[DatagramCapability.LocalAddressReceive] == Support.Present)) {
                assertEquals(LocalAddress.of(addrB), d.localAddress)
            }
        }

    @Test
    fun controlPlaneDegradesToSentinelsWhenAbsent() =
        runTest {
            val net = MemoryDatagramNetwork(DatagramCapabilities.None)
            val a = net.bind(addrA)
            val b = net.bind(addrB)
            b.send(
                payload("cp"),
                to = addrA,
                options =
                    DatagramSendOptions(
                        ecn = EcnPreference.Ect0,
                        hopLimit = HopLimitPreference.Hops(55),
                        source = SourceAddress.From(addrB),
                    ),
            )
            val d = assertIs<CopiedReceive.Received>(a.receiveCopied()).datagram
            // Absent read capabilities → typed absent states, never fabricated values.
            assertEquals(Ecn.Unknown, d.ecn)
            assertEquals(HopLimit.Unknown, d.hopLimit)
            assertFalse(d.localAddress.fold({ true }, { false }))
        }

    @Test
    fun dontFragmentIsNeverSilentlyClaimedWhenAbsent() =
        runTest {
            // Correctness-critical: an endpoint that can't set DF must advertise it absent, so a
            // consumer (quiche) holds its MTU floor instead of mis-fragmenting.
            assertEquals(Support.Absent, MemoryDatagramNetwork(DatagramCapabilities.None).capabilities[DatagramCapability.DontFragment])
            assertEquals(Support.Present, MemoryDatagramNetwork(FullMemoryCapabilities).capabilities[DatagramCapability.DontFragment])
        }

    @Test
    fun nativeMemoryRequirementIsOrthogonalToTheControlPlane() =
        runTest {
            // A consumer allocating its own outbound datagrams reads this at construction to pick a
            // BufferFactory, instead of discovering the requirement as a send-time failure.
            // Defaulted false, so an endpoint that doesn't need a raw address says nothing.
            assertEquals(BufferMemory.AnyBuffer, DatagramCapabilities.None[DatagramCapability.SendBuffers])
            // Full control-plane capability does not imply the requirement: an in-memory send copies.
            assertEquals(BufferMemory.AnyBuffer, MemoryDatagramNetwork(FullMemoryCapabilities).capabilities[DatagramCapability.SendBuffers])
            // ...and the requirement does not imply any control-plane capability either.
            val rawAddressOnly = DatagramCapabilities { set(DatagramCapability.SendBuffers, BufferMemory.NativeOnly) }
            assertEquals(BufferMemory.NativeOnly, rawAddressOnly[DatagramCapability.SendBuffers])
            assertEquals(Support.Absent, rawAddressOnly[DatagramCapability.DontFragment])
            assertEquals(Support.Absent, rawAddressOnly[DatagramCapability.EcnSend])
        }

    // ---- batching hooks (§10.5) ----

    @Test
    fun sendBatchDefaultFansOut() =
        runTest {
            val net = MemoryDatagramNetwork()
            val a = net.bind(addrA)
            val b = net.bind(addrB)
            a.sendBatch(
                listOf(
                    OutboundDatagram(payload("1"), to = addrB),
                    OutboundDatagram(payload("2"), to = addrB),
                    OutboundDatagram(payload("3"), to = addrB),
                ),
            )
            assertEquals("1", b.receiveCopied().text())
            assertEquals("2", b.receiveCopied().text())
            assertEquals("3", b.receiveCopied().text())
        }

    @Test
    fun connectedSendBatchSharesOneControlPlaneAndFansOutToFixedPeer() =
        runTest {
            val net = MemoryDatagramNetwork()
            val (a, b) = net.connectedPair(addrA, addrB)
            // The GSO-shaped connected batch: bare payloads, one shared options, fixed destination.
            a.sendBatch(listOf(payload("1"), payload("2"), payload("3")))
            assertEquals("1", b.receiveCopied().text())
            assertEquals("2", b.receiveCopied().text())
            assertEquals("3", b.receiveCopied().text())
        }
}

/**
 * A downstream transport's close reason, as a module this one cannot import would declare it —
 * the stand-in that pins [DatagramCloseReason]'s open-interface supertyping contract (quic's
 * `QuicError : DatagramCloseReason` is the real instance of this shape).
 */
@OptIn(ExperimentalDatagramApi::class)
private object FakeTransportError : DatagramCloseReason {
    override fun toString(): String = "FakeTransportError"
}
