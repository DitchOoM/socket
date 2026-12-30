package com.ditchoom.http.h2

import com.ditchoom.http.Method
import kotlin.test.Test
import kotlin.test.assertEquals

/** A header block that nobody gets is decoded for the table alone: a large one counts as an empty frame does, and a small one for nothing. */
class UnwantedBlockTest {
    private val most = (H2AbuseLimits.Default.emptyFrames as H2Rate.Bucket).burst

    // A value of 1500 octets kept in the table, then asked for again in one octet.
    private val entry = bytes(0x40, 1) + ascii("x") + bytes(0x7F, 0xDD, 0x0A) + ByteArray(1500) { 'v'.code.toByte() }
    private val again = ByteArray(12) { (0x80 or 62).toByte() }
    private val small = bytes(0x40, 1) + ascii("t") + bytes(1) + ascii("v")

    private fun ServerRig.goneAfter(
        times: Int,
        block: (Int) -> ByteArray,
    ): Long {
        for (i in 0 until times) feed(block(i))
        return goAwayCode(frames())
    }

    /** Stream 1 is over by this side's reset: what the peer sent before it heard is ignored. */
    private fun afterAReset(): ServerRig {
        val rig = ServerRig()
        rig.feed(headers(1, 0, getBlock, entry, literal("Upper", "case")))
        return rig
    }

    @Test
    fun largeOnesForAStreamThatIsOverAreCounted() {
        assertEquals(-1L, afterAReset().goneAfter(most) { headers(1, END_STREAM, again) })
        assertEquals(H2Code.EnhanceYourCalm.wire, afterAReset().goneAfter(most + 1) { headers(1, END_STREAM, again) })
    }

    @Test
    fun trailersForAStreamThatIsOverAreNot() {
        assertEquals(-1L, afterAReset().goneAfter(10 * most) { headers(1, END_STREAM, small) })
    }

    private fun full(): ServerRig {
        val rig = ServerRig(H2ServerSettings.Default.withProtocol(H2Settings.Default.withMaxConcurrentStreams(1)))
        rig.feed(headers(1, 0, getBlock, entry))
        return rig
    }

    @Test
    fun largeRequestsRefusedForWantOfRoomAreCounted() {
        assertEquals(-1L, full().goneAfter(most) { headers(2 * it + 3, END_STREAM, getBlock, again) })
        assertEquals(H2Code.EnhanceYourCalm.wire, full().goneAfter(most + 1) { headers(2 * it + 3, END_STREAM, getBlock, again) })
        assertEquals(-1L, full().goneAfter(10 * most) { headers(2 * it + 3, END_STREAM, getBlock) })
    }

    private fun clientAfter(
        times: Int,
        block: ByteArray,
    ): Long {
        val rig = Rig()
        rig.open(request(Method.Get, "/", "host" to "h"))
        rig.feed(headers(1, 0, bytes(0x08, 3) + ascii("103"), entry))
        repeat(times) { rig.feed(headers(1, 0, bytes(0x08, 3) + ascii("103"), block)) }
        return rig.goAwayCode(rig.frames())
    }

    @Test
    fun largeInterimHeadsAreCounted() {
        assertEquals(-1L, clientAfter(most - 1, again))
        assertEquals(H2Code.EnhanceYourCalm.wire, clientAfter(most + 1, again))
    }
}
