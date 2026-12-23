package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.quiche.StreamRecvStep
import com.ditchoom.quic.quiche.core.stream.StreamBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A reader with no memory of its own on a scripted stream: frames are one length byte and as many bytes after it. */
class StreamRemainderTests {
    private val factory = leakedMemory()
    private val through = LentRoom(factory, 8)
    private val rest = StreamRemainder(factory, most = 300)
    private val live = Script()
    private val frames = ArrayList<List<Int>>()
    private val said = ArrayList<String>()
    private var room = ReaderRoom.More
    private var mostFrames = Int.MAX_VALUE

    /** Takes whole frames, at most [mostFrames] a call, and leaves the part of the next. */
    private val reader =
        FrameReader { bytes, after ->
            var taken = 0
            while (bytes.remaining() > 0 && taken < mostFrames) {
                val length = bytes.get(bytes.position()).toInt() and 0xFF
                if (bytes.remaining() <= length) break
                bytes.readByte()
                frames += List(length) { bytes.readByte().toInt() and 0xFF }
                taken++
            }
            if (after !is StreamAfter.More) said += "${after::class.simpleName} with ${bytes.remaining()} left"
            room
        }

    /** quiche, or what an end kept: gives its pieces once each, as many bytes as asked at most. */
    private class Script : StreamBytes {
        val bytes = ArrayDeque<Int>()
        var after: StreamRecvStep = StreamRecvStep.error(StreamRecvStep.QUICHE_ERR_DONE_CODE)
        var takes = 0

        override fun take(
            address: Long,
            room: Int,
        ): StreamRecvStep {
            takes++
            if (bytes.isEmpty()) return after
            val count = minOf(room, bytes.size)
            repeat(count) { UnsafeMemory.putByte(address + it, bytes.removeFirst().toByte()) }
            return StreamRecvStep.data(count, false)
        }
    }

    @AfterTest
    fun letGo() {
        rest.free()
        through.free()
    }

    @Test
    fun aReaderThatTakesEverythingKeepsNoMemory() {
        live.bytes += listOf(2, 7, 8, 1, 9)
        assertEquals(FrameOffer.Dry, rest.offer(live, through, reader))
        assertEquals(listOf(listOf(7, 8), listOf(9)), frames)
        assertEquals(0, rest.size())
    }

    @Test
    fun aFrameCutAtEveryByteIsShownWholeOnce() {
        val frame = listOf(5, 1, 2, 3, 4, 5)
        for (byte in frame) {
            live.bytes += byte
            assertEquals(FrameOffer.Dry, rest.offer(live, through, reader))
        }
        assertEquals(listOf(frame.drop(1)), frames)
        assertEquals(0, rest.size())
    }

    @Test
    fun aFrameLongerThanTheLentBufferGrowsItsOwn() {
        live.bytes += listOf(200) + List(200) { it } + listOf(1, 3)
        assertEquals(FrameOffer.Dry, rest.offer(live, through, reader))
        assertEquals(listOf(List(200) { it }, listOf(3)), frames)
        assertEquals(0, rest.size())
    }

    @Test
    fun bytesNoFrameEndsInAreTooLongAtTheBound() {
        val takesNothing = FrameReader { _, _ -> ReaderRoom.More }
        live.bytes += List(1_000) { 1 }
        assertEquals(FrameOffer.TooLong, rest.offer(live, through, takesNothing))
        assertEquals(true, live.bytes.size >= 1_000 - rest.most - 1, "the stream keeps the rest: ${live.bytes.size}")
    }

    @Test
    fun aReaderThatHoldsHasNothingTakenForItUntilItIsOfferedAgain() {
        live.bytes += listOf(1, 11, 1, 12, 1, 13, 1, 14, 1, 15)
        mostFrames = 1
        room = ReaderRoom.Hold
        assertEquals(FrameOffer.Held, rest.offer(live, through, reader))
        assertEquals(1, live.takes)
        assertEquals(listOf(listOf(11)), frames)
        mostFrames = Int.MAX_VALUE
        room = ReaderRoom.More
        assertEquals(FrameOffer.Dry, rest.offer(live, through, reader))
        assertEquals(listOf(11, 12, 13, 14, 15), frames.map { it.single() })
    }

    /** The connection ends under a reader that holds: what it left, then what the end kept, then the end; nothing twice, nothing lost. */
    @Test
    fun aReaderThatHeldAtTheConnectionsEndGoesOnWhereItStopped() {
        live.bytes += listOf(1, 11, 3, 21, 22)
        room = ReaderRoom.Hold
        assertEquals(FrameOffer.Held, rest.offer(live, through, reader))
        assertEquals(2 + 1, rest.size(), "the half frame is this side's")
        val kept = Script()
        kept.bytes += listOf(23, 1, 31)
        kept.after = StreamRecvStep.Gone
        room = ReaderRoom.More
        assertEquals(FrameOffer.Over, rest.offer(kept, through, reader))
        assertEquals(listOf(listOf(11), listOf(21, 22, 23), listOf(31)), frames)
        assertEquals(listOf("Gone with 0 left"), said)
    }

    @Test
    fun aHeldReaderIsShownWhatItLeftThoughNothingCameSince() {
        live.bytes += listOf(1, 11, 1, 12)
        mostFrames = 1
        room = ReaderRoom.Hold
        assertEquals(FrameOffer.Held, rest.offer(live, through, reader))
        assertEquals(FrameOffer.Held, rest.offer(live, through, reader))
        assertEquals(listOf(listOf(11), listOf(12)), frames)
    }

    @Test
    fun aStreamThatEndsInsideAFrameSaysSoWithTheEnd() {
        live.bytes += listOf(3, 1)
        assertEquals(FrameOffer.Dry, rest.offer(live, through, reader))
        live.after = StreamRecvStep.data(0, true)
        assertEquals(FrameOffer.Over, rest.offer(live, through, reader))
        assertEquals(listOf("Finished with 2 left"), said)
        assertEquals(0, rest.size(), "what was cut short is given back")
    }

    @Test
    fun aResetReachesTheReaderWithItsCode() {
        live.after = StreamRecvStep.reset(QuicAppErrorCode(5L))
        var code = -1L
        val hears = FrameReader { _, after -> ReaderRoom.More.also { code = (after as StreamAfter.Reset).code.value } }
        assertEquals(FrameOffer.Over, rest.offer(live, through, hears))
        assertEquals(5L, code)
    }
}
