@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.io.decode

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.asTheAppThrewIt
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A decoder that reads one 8-byte frame; the clock the ask reads moves [step] a reading, so a decode "takes" as long as the test says. */
class LoopFrameAskDemotionTests {
    private class SteppedClock : Clock {
        var step = 0L
        private var at = 0L

        override fun now(): Nanos {
            at += step
            return Nanos(at)
        }

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    private class Eight :
        Decoder<Int>,
        FrameDetector {
        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int {
            buffer.readInt()
            return buffer.readInt()
        }

        override fun frameSize(
            stream: StreamProcessor,
            baseOffset: Int,
        ): FrameSize = FrameSize.declared(0, 8L)
    }

    private fun frame(value: Int): ReadBuffer {
        val bytes = BufferFactory.Default.allocate(8.bytes)
        bytes.writeInt(8)
        bytes.writeInt(value)
        bytes.resetForRead()
        return bytes
    }

    @Test
    fun aDecodeThatOverranItsClassIsTheReadersFromThenOnAndAnotherDecoderIsNot() {
        val clock = SteppedClock()
        val ask = LoopFrameAsk(clock = clock)
        val slow = Eight()
        val other = Eight()

        ask.arm(slow, slow, 64)
        assertTrue(ask.offer(frame(1)), "a decode that took no time is the loop's")
        assertEquals(1, ask.takeValue())
        ask.disarm()
        assertEquals(0L, ask.demotions)

        // One overrun is a cold class; a good decode after it clears the strike.
        clock.step = 1_000_000L
        ask.arm(slow, slow, 64)
        assertTrue(ask.offer(frame(2)), "the decode that overran still answers: its value is right")
        assertEquals(2, ask.takeValue())
        ask.disarm()
        clock.step = 0L
        ask.arm(slow, slow, 64)
        assertTrue(ask.offer(frame(3)))
        ask.takeValue()
        ask.disarm()
        assertEquals(1L, ask.overruns)
        assertEquals(0L, ask.demotions)

        // Three in a row are the codec's.
        clock.step = 1_000_000L
        repeat(3) { n ->
            ask.arm(slow, slow, 64)
            assertTrue(ask.offer(frame(10 + n)), "decode ${n + 1} of the run is still the loop's")
            ask.takeValue()
            ask.disarm()
        }
        assertEquals(4L, ask.overruns)
        assertEquals(1L, ask.demotions)

        clock.step = 0L
        ask.arm(slow, slow, 64)
        val bytes = frame(5)
        assertFalse(ask.offer(bytes), "a decoder that overran three times running is not offered the loop again")
        assertEquals(LoopFrameAsk.Answer.None, ask.answer)
        assertEquals(0, bytes.position(), "its bytes are the reader's, untouched")
        ask.disarm()

        ask.arm(other, other, 64)
        assertTrue(ask.offer(frame(4)), "another decoder on the link keeps the loop")
        assertEquals(4, ask.takeValue())
        ask.disarm()
        assertEquals(1L, ask.demotions)
    }

    /** The thread that offers has other connections: a `TODO()` in one link's codec is that link's read, and no more. */
    @Test
    fun anErrorOfTheCodecIsTheReadsAnswerAndNothingTheOfferingThreadSees() {
        val eight = Eight()
        val undone = NotImplementedError("decode this")
        val throwing =
            object : Decoder<Int>, FrameDetector by eight {
                override fun decode(
                    buffer: ReadBuffer,
                    context: DecodeContext,
                ): Int = throw undone
            }
        val ask = LoopFrameAsk(clock = SteppedClock())
        ask.arm(throwing, throwing, 64)
        val bytes = frame(1)
        assertTrue(ask.offer(bytes), "the read has its answer")
        assertEquals(LoopFrameAsk.Answer.Rejected, ask.answer)
        assertSame(undone, ask.takeFailure().asTheAppThrewIt())
        assertEquals(0 to 8, bytes.position() to bytes.limit(), "the bytes are as they were")
        ask.disarm()

        val unframed =
            object : FrameDetector {
                override fun frameSize(
                    stream: StreamProcessor,
                    baseOffset: Int,
                ): FrameSize = throw undone
            }
        ask.arm(eight, unframed, 64)
        assertFalse(ask.offer(bytes), "a framing that throws is the reader's to find out")
        ask.disarm()
    }

    @Test
    fun aColdDecoderIsDemotedThenRestoredAndASlowOneStaysTheReaders() {
        val clock = SteppedClock()
        val ask = LoopFrameAsk(clock = clock)
        val decoder = Eight()

        fun offerOne(n: Int): Boolean {
            ask.arm(decoder, decoder, 64)
            val onLoop = ask.offer(frame(n))
            if (onLoop) ask.takeValue()
            ask.disarm()
            return onLoop
        }
        // Cold: three overruns demote it.
        clock.step = 1_000_000L
        repeat(3) { assertTrue(offerOne(it)) }
        assertEquals(1L, ask.demotions)
        // Warm: it is the reader's for the wait, then the probe is decoded on the loop and, being fast, restores it.
        clock.step = 0L
        var onReader = 0
        while (!offerOne(100 + onReader)) onReader++
        assertEquals(DecodeDemotions.FIRST_REPROBE_FRAMES - 1, onReader, "frames on the reader before the probe")
        assertEquals(1L, ask.reprobes)
        assertEquals(1L, ask.restored)
        assertTrue(offerOne(7), "restored: the loop's again")
        assertEquals(1L, ask.demotions)
    }
}
