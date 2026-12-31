package com.ditchoom.websocket

import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.testkit.LiveBuffers
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every way the upgrade can end leaves no buffer of the carrier's behind, and a response that comes in many small pieces
 * costs no more memory than one that comes whole. The buffers are counted by the test kit's [LiveBuffers].
 */
class WsHandshakeLeakTest {
    private class Rig(
        val memory: LiveBuffers = LiveBuffers(),
        request: WsRequest = WsRequest("example.com", "/"),
    ) {
        val above = Recorder()
        val clock = VirtualClock()
        val carrier =
            WsCarrier(
                above,
                request,
                WsCloseCode.Decoder,
                Limits.Default.maxMessageBytes.inWholeBytes,
                1L shl 24,
                memory,
                SeededRandomSource(1),
                LaneWake { },
            )
        val h = MachineHarness(carrier, clock, 1 shl 20, 1 shl 20)

        fun requestText(): String {
            h.room(1 shl 16)
            return h.written()
        }
    }

    private fun assertClean(
        rig: Rig,
        what: String,
    ) {
        assertTrue(rig.above.ends.isNotEmpty(), "$what: the machine above never heard an end")
        assertEquals(0, rig.memory.live, "$what: ${rig.memory.live} of ${rig.memory.allocations} buffers never given back")
    }

    @Test
    fun aRefusedUpgradeGivesEverythingBack() {
        val rig = Rig()
        rig.requestText()
        rig.h.feed("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n")
        rig.h.room(1 shl 16)
        assertClean(rig, "403")
    }

    @Test
    fun aResponseThatIsNotHttpGivesEverythingBack() {
        val rig = Rig()
        rig.requestText()
        rig.h.feed("not http at all\r\n\r\n")
        rig.h.room(1 shl 16)
        assertClean(rig, "garbage")
    }

    @Test
    fun aWrongAcceptKeyGivesEverythingBack() {
        val rig = Rig()
        val req = rig.requestText()
        rig.h.feed(switching(req).replace(Regex("Sec-WebSocket-Accept: [^\r]*"), "Sec-WebSocket-Accept: AAAAAAAAAAAAAAAAAAAAAAAAAAA="))
        rig.h.room(1 shl 16)
        assertClean(rig, "wrong accept")
    }

    @Test
    fun aLinkLostInTheMiddleOfTheResponseGivesEverythingBack() {
        val rig = Rig()
        val req = rig.requestText()
        rig.h.feed(switching(req).take(40))
        rig.h.lose()
        assertClean(rig, "lost mid response")
    }

    @Test
    fun aPeerThatNeverAnswersEndsTheHandshakeAndGivesEverythingBack() {
        val rig = Rig(request = WsRequest("example.com", "/").withHandshakeWithin(kotlin.time.Duration.parse("1s")))
        rig.requestText()
        rig.h.advance(2_000_000_000L)
        assertClean(rig, "handshake timeout")
    }

    @Test
    fun aResponseInManyPiecesAllocatesNoMoreThanOneInOnePiece() {
        val whole = Rig()
        val wholeResponse = switching(whole.requestText())
        whole.h.feed(wholeResponse)
        val dribbled = Rig()
        val response = switching(dribbled.requestText())
        for (c in response) dribbled.h.feed(c.toString())
        assertEquals(whole.memory.allocations, dribbled.memory.allocations, "${response.length} pieces made more buffers than one piece")
        dribbled.h.lose()
        assertClean(dribbled, "dribbled then lost")
    }
}
