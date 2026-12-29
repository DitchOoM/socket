@file:OptIn(EngineApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.capsule
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.http.h3.isMalformedInput
import com.ditchoom.sansio.EngineApi
import com.ditchoom.testshared.FixtureBuffers
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A relay's capsules, addresses and fields (draft-ietf-masque-connect-udp-listen-16), octet by octet. */
class UdpRelayWireTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private fun written(capsule: RelayCapsule): List<Int> {
        val size = CapsuleInData.encodedBytes(capsule, EncodeContext.Empty)
        val buffer = FixtureBuffers.allocate(size.bytes)
        CapsuleInData.encode(buffer, capsule, EncodeContext.Empty)
        buffer.resetForRead()
        assertEquals(size, buffer.remaining(), "$capsule")
        return H3Wire.ints(buffer)
    }

    /** The capsules of the draft's own example (Appendix A). */
    @Test
    fun theDraftsExampleIsWhatIsWritten() {
        val anyone = RelayCapsule.Assign(id = 2, meaning = ContextMeaning.EachNamesIts)
        assertEquals(listOf(0x00, 4, 0x11, 2, 2, 0), written(anyone))
        val one = RelayCapsule.Assign(id = 4, meaning = ContextMeaning.One(at("203.0.113.11", 60_000)))
        assertEquals(listOf(0x00, 10, 0x11, 8, 4, 4, 203, 0, 113, 11, 0xEA, 0x60), written(one))
        assertEquals(listOf(0x00, 3, 0x12, 1, 2), written(RelayCapsule.Ack(id = 2)))
        assertEquals(listOf(0x00, 3, 0x13, 1, 2), written(RelayCapsule.Close(id = 2)))
    }

    private val capsules =
        listOf(1L, 2L, 63L, 64L, 16_384L, 4_611_686_018_427_387_902L).flatMap { id ->
            listOf(
                RelayCapsule.Assign(id = id, meaning = ContextMeaning.EachNamesIts) to assignForAnyone(id),
                RelayCapsule.Assign(id = id, meaning = ContextMeaning.One(BEN)) to assign(id, BEN),
                RelayCapsule.Assign(id = id, meaning = ContextMeaning.One(CARL)) to assign(id, CARL),
                RelayCapsule.Ack(id = id) to ack(id),
                RelayCapsule.Close(id = id) to close(id),
            )
        }

    @Test
    fun everyCapsuleIsReadBackAsItWasWritten() {
        for ((capsule, wire) in capsules) {
            assertEquals(dataFrame(wire), written(capsule))
            assertEquals(capsule, RelayCapsuleCodec.decode(wired(wire), DecodeContext.Empty))
            assertTrue(wire.size - 2 <= RelayCapsule.LONGEST, "$capsule")
        }
    }

    /** A value that ends early or late is no capsule, though its length is right. */
    @Test
    fun aValueOfAnotherLengthIsMalformed() {
        for ((capsule, wire) in capsules) {
            val value = wire.drop(2)
            for (kept in 0 until value.size) refused(wire[0], value.take(kept), "$capsule cut at $kept")
            refused(wire[0], value + 1, "$capsule and one more")
        }
        for (version in listOf(1, 3, 5, 7, 255)) refused(0x11, listOf(2, version) + onWire(BEN).drop(1), "IP version $version")
        refused(0x11, listOf(2) + onWire(BEN).dropLast(2) + listOf(0, 0), "port 0")
    }

    private fun refused(
        type: Int,
        value: List<Int>,
        what: String,
    ) {
        val thrown = assertFails(what) { RelayCapsuleCodec.decode(wired(capsule(type.toLong(), value)), DecodeContext.Empty) }
        assertTrue(isMalformedInput(thrown), "$what: $thrown")
    }

    @Test
    fun anAddressOnTheWireHasOneFormHoweverItIsWritten() {
        val plain = wired(onWire(BEN))
        val mapped = wired(listOf(6) + List(10) { 0 } + listOf(0xFF, 0xFF, 8, 8, 4, 4) + listOf(0xC3, 0x50))
        for (buffer in listOf(plain, mapped)) {
            val form = AddressForm.at(buffer)
            assertEquals(BEN, form.address(buffer, 0))
            val key = RelayPeer.keyOf(BEN)
            assertEquals(
                Triple(key.hi, RelayPeer.mappedLo(key), 50_000),
                Triple(form.hi(buffer, 0), form.lo(buffer, 0), form.port(buffer, 0)),
            )
        }
        // `::8.8.4.4` is another address than 8.8.4.4.
        val compatible = wired(listOf(6) + List(12) { 0 } + listOf(8, 8, 4, 4) + listOf(0xC3, 0x50))
        assertTrue(!RelayPeer(BEN, 0).isAt(AddressForm.V6.hi(compatible, 0), AddressForm.V6.lo(compatible, 0), 50_000))
    }

    private fun bind(vararg values: String) = saysBind(values.map { QpackHeaderField("connect-udp-bind", it) })

    @Test
    fun theBindFieldIsTrueOnceOrNothing() {
        assertTrue(bind("?1"))
        assertTrue(bind(" ?1 "))
        assertTrue(bind("?1;later=2"), "parameters are ignored")
        for (other in listOf("?0", "1", "true", "", "?1, ?1", "\"?1\"", "?11", "?1 x")) assertTrue(!bind(other), other)
        assertTrue(!bind("?1", "?1"), "twice is a List")
        assertTrue(!bind())
    }

    private fun addresses(vararg values: String): List<SocketAddress> =
        when (val read = publicAddressesIn(values.map { QpackHeaderField("proxy-public-address", it) })) {
            is PublicAddresses.Given -> listOf(read.first) + read.others
            PublicAddresses.None -> emptyList()
        }

    @Test
    fun thePublicAddressesAreAListOfStrings() {
        val both = listOf(at("192.0.2.45", 54_321), at("2001:db8::1234", 54_321))
        val text = "\"192.0.2.45:54321\", \"[2001:db8::1234]:54321\""
        assertEquals(text, publicAddressField(both))
        assertEquals(both, addresses(text))
        assertEquals(both, addresses("\"192.0.2.45:54321\"", "\"[2001:db8::1234]:54321\""), "over two lines")
        val wrong =
            listOf(
                "",
                "192.0.2.45:54321",
                "\"192.0.2.45\"",
                "\"192.0.2.45:0\"",
                "\"192.0.2.45:65536\"",
                "\"[192.0.2.45]:1\"",
                "\"2001:db8::1:1\"",
                "\"[fe80::1%eth0]:1\"",
                "\"proxy.example:1\"",
                "\":1\"",
                "\"192.0.2.45:1\", 7",
                "\"192.0.2.45:1\", \"x\"",
            )
        for (value in wrong) assertEquals(emptyList(), addresses(value), value)
    }

    @Test
    fun aRequestForAnyoneHasAStarForHostAndPort() {
        for (path in listOf(UdpProxyPath.WellKnown, UdpProxyPath("/m{?target_host,target_port}"))) {
            assertEquals(PathRead.Anyone, path.read(path.expandForAnyone()))
            assertTrue("%2A" in path.expandForAnyone() && "*" !in path.expandForAnyone(), "the draft wants it encoded")
        }

        fun read(
            host: String,
            port: String,
        ) = UdpProxyPath.WellKnown.read("/.well-known/masque/udp/$host/$port/")
        assertEquals(PathRead.Anyone, read("*", "*"))
        assertEquals(PathRead.Anyone, read("%2a", "%2A"))
        assertEquals(PathRead.BadTarget, read("*", "443"))
        assertEquals(PathRead.BadTarget, read("192.0.2.6", "%2A"))
        assertEquals(PathRead.BadTarget, read("**", "*"))
        assertEquals(Dial("192.0.2.6", 443), assertIs<PathRead.Target>(read("192.0.2.6", "443")).target)
    }

    @Test
    fun aRangeOfPortsIsOne() {
        assertFailsWith<UdpRelayPortsOutOfOrder> { UdpRelayPorts(at("::", 2).port, at("::", 1).port) }.let { }
        for (senders in listOf(0, 1_025)) assertFailsWith<UdpTunnelLimitOutOfRange> { UdpRelayLimits.Default.withSenders(senders) }.let { }
        assertEquals(IpAddress("9.9.9.9"), AT_PROXY)
    }
}
