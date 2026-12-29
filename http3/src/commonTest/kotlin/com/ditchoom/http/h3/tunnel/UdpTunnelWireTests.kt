package com.ditchoom.http.h3.tunnel

import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.varint
import com.ditchoom.testshared.FixtureBuffers
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A tunnel's HTTP datagram (RFC 9298 section 5): the Context ID and what is behind it, cut at every octet. */
class UdpTunnelWireTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    @Test
    fun contextZeroIsAPayloadInEveryLengthOfItsVarint() {
        for (zero in listOf(listOf(0x00), listOf(0x40, 0), listOf(0x80, 0, 0, 0), listOf(0xC0, 0, 0, 0, 0, 0, 0, 0))) {
            val datagram = wired(zero + listOf(7, 8))
            assertEquals(TunnelDatagram.Payload, readContext(datagram), "$zero")
            assertEquals(2, datagram.remaining())
            assertEquals(7, datagram.readByte().toInt())
        }
    }

    @Test
    fun anEmptyPayloadIsOne() = assertEquals(TunnelDatagram.Payload, readContext(wired(listOf(0))))

    @Test
    fun everyOtherContextIsUnknownAndEveryCutOfOneIsCut() {
        for (id in listOf(1L, 2L, 63L, 64L, 16_383L, 16_384L, 1_073_741_824L, 4_611_686_018_427_387_903L)) {
            val whole = varint(id)
            assertEquals(TunnelDatagram.UnknownContext, readContext(wired(whole + listOf(1))), "$id")
            for (cut in whole.indices) {
                val datagram = if (cut == 0) FixtureBuffers.allocate(1.bytes).apply { resetForRead() } else wired(whole.take(cut))
                assertEquals(TunnelDatagram.ContextIdCut, readContext(datagram), "$id cut at $cut")
            }
        }
    }

    @Test
    fun aPayloadNoUdpPacketHasIsTooLong() {
        fun of(size: Int) =
            FixtureBuffers.allocate((size + 1).bytes).apply {
                repeat(size + 1) { writeByte(0) }
                resetForRead()
            }
        assertEquals(TunnelDatagram.Payload, readContext(of(65_527)))
        assertEquals(TunnelDatagram.PayloadTooLong, readContext(of(65_528)))
    }
}
