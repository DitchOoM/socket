package com.ditchoom.websocket

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * A frame cut by a read boundary at any byte comes out the same as one that arrived whole: the header split in every
 * place (2, 4 and 10 byte headers), the payload split, a message of fragments with a ping between them, and two frames
 * in one read split inside either. Frames from a server are never masked (a masked one is refused, see [WsCarrierTest]).
 */
class WsStraddleTest {
    private fun pattern(
        size: Int,
        seed: Int,
    ) = ByteArray(size) { (it * 31 + seed).toByte() }

    /** Feeds [wire] in two reads cut at [cut] and answers the messages the machine above received. */
    private fun deliver(
        wire: ByteArray,
        cut: Int,
    ): List<ByteArray> {
        val rig = Rig().open()
        rig.feed(wire.copyOfRange(0, cut))
        rig.feed(wire.copyOfRange(cut, wire.size))
        rig.h.assertNothingKept()
        return rig.above.messageBytes
    }

    private fun everyCut(
        wire: ByteArray,
        expected: List<ByteArray>,
        cuts: Iterable<Int> = 0..wire.size,
    ) {
        for (cut in cuts) {
            val got = deliver(wire, cut)
            assertEquals(expected.size, got.size, "messages, cut at $cut of ${wire.size}")
            for (i in expected.indices) assertContentEquals(expected[i], got[i], "message $i, cut at $cut of ${wire.size}")
        }
    }

    @Test
    fun emptyAndSmallFramesAtEveryCut() {
        for (size in intArrayOf(0, 1, 5, 125)) {
            val payload = pattern(size, size)
            everyCut(serverFrame(2, payload), listOf(payload))
        }
    }

    @Test
    fun sixteenBitLengthHeaderAtEveryCut() {
        for (size in intArrayOf(126, 300)) {
            val payload = pattern(size, size)
            everyCut(serverFrame(2, payload), listOf(payload))
        }
    }

    @Test
    fun sixtyFourBitLengthHeaderAndPayloadCuts() {
        val payload = pattern(65_536 + 9, 3)
        val wire = serverFrame(2, payload)
        val cuts = (0..16) + listOf(1_000, 32_768, 65_535, 65_536, wire.size - 9, wire.size - 1, wire.size)
        everyCut(wire, listOf(payload), cuts)
    }

    @Test
    fun textMessageWithAMultibyteCharacterSplitAtEveryCut() {
        val text = "café € 😀 end"
        val bytes = text.encodeToByteArray()
        val wire = serverFrame(1, bytes)
        for (cut in 0..wire.size) {
            val rig = Rig().open()
            rig.feed(wire.copyOfRange(0, cut))
            rig.feed(wire.copyOfRange(cut, wire.size))
            assertEquals(listOf(text), rig.above.messages.map { it.second }, "cut at $cut")
        }
    }

    @Test
    fun fragmentedMessageWithAPingBetweenFragmentsAtEveryCut() {
        val a = pattern(40, 1)
        val b = pattern(130, 2)
        val c = pattern(7, 3)
        val wire =
            serverFrame(2, a, fin = false) + serverFrame(9, byteArrayOf(1, 2)) + serverFrame(0, b, fin = false) + serverFrame(0, c)
        everyCut(wire, listOf(a + b + c))
    }

    @Test
    fun twoFramesInOneReadSplitInsideEither() {
        val first = pattern(200, 4)
        val second = pattern(3, 5)
        val wire = serverFrame(2, first) + serverFrame(2, second)
        everyCut(wire, listOf(first, second))
    }

    @Test
    fun threeReadsOfOneFrameWithTheCutsInTheHeaderAndThePayload() {
        val payload = pattern(70_000, 6)
        val wire = serverFrame(2, payload)
        for (first in 1..11) {
            val rig = Rig().open()
            rig.feed(wire.copyOfRange(0, first))
            rig.feed(wire.copyOfRange(first, 20_000))
            rig.feed(wire.copyOfRange(20_000, wire.size))
            assertEquals(1, rig.above.messageBytes.size, "first cut at $first")
            assertContentEquals(payload, rig.above.messageBytes.single(), "first cut at $first")
        }
    }
}
