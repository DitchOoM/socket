package com.ditchoom.io.decode

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import kotlin.test.Test
import kotlin.test.assertEquals

/** The one placement rule both transports use: three overruns in a row take a decoder back from the loop. */
class DecodeDemotionsTests {
    private class Small :
        Decoder<Int>,
        DeclaresDecodeCost {
        override val decodeCost = DecodeCost.Parse

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt()
    }

    private val policy = DecodePolicy.Measured
    private val slow = 5_000_000L

    @Test
    fun threeOverrunsInARowDemoteAndAGoodDecodeClearsTheRun() {
        val rule = DecodeDemotions()
        val decoder = Small()
        assertEquals(DecodePlace.Loop, rule.place(policy, decoder, 16))
        assertEquals(true, rule.settle(policy, decoder, 16, slow))
        assertEquals(true, rule.settle(policy, decoder, 16, slow))
        assertEquals(false, rule.settle(policy, decoder, 16, 100L), "a good decode clears the run")
        assertEquals(true, rule.settle(policy, decoder, 16, slow))
        assertEquals(true, rule.settle(policy, decoder, 16, slow))
        assertEquals(DecodePlace.Loop, rule.place(policy, decoder, 16), "two since the good one")
        assertEquals(true, rule.settle(policy, decoder, 16, slow))
        assertEquals(DecodePlace.Worker, rule.place(policy, decoder, 16))
        assertEquals(1L, rule.demotions)
        assertEquals(5L, rule.overruns)
        assertEquals(DecodePlace.Loop, rule.place(policy, Small(), 16), "another decoder is not taken back")
    }
}
