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

    /** Asks the rule about [frames] frames of [decoder], settling each that goes to the loop with [tookNanos]. Returns how many went to the loop. */
    private fun run(
        rule: DecodeDemotions,
        decoder: Decoder<*>,
        frames: Int,
        tookNanos: () -> Long,
    ): Int {
        var onLoop = 0
        repeat(frames) {
            if (rule.place(policy, decoder, 16) == DecodePlace.Loop) {
                onLoop++
                rule.settle(policy, decoder, 16, tookNanos())
            }
        }
        return onLoop
    }

    @Test
    fun aColdDecoderIsDemotedThenRestoredByAGoodProbe() {
        val rule = DecodeDemotions()
        val decoder = Small()
        // Cold: three overruns demote it.
        assertEquals(3, run(rule, decoder, 3) { slow })
        assertEquals(1L, rule.demotions)
        assertEquals(DecodePlace.Worker, rule.place(policy, decoder, 16))
        // Warm now: it spends FIRST_REPROBE_FRAMES asks on the reader (one of them was the ask just made), then one probe on the loop.
        var asks = 1
        while (rule.place(policy, decoder, 16) == DecodePlace.Worker) {
            asks++
        }
        assertEquals(DecodeDemotions.FIRST_REPROBE_FRAMES, asks + 1, "the probe is the ${DecodeDemotions.FIRST_REPROBE_FRAMES}th ask")
        assertEquals(1L, rule.reprobes)
        assertEquals(false, rule.settle(policy, decoder, 16, 100L), "a fast probe")
        assertEquals(1L, rule.restored)
        assertEquals(DecodePlace.Loop, rule.place(policy, decoder, 16), "restored: the loop's again")
        assertEquals(1L, rule.demotions)
        assertEquals(3L, rule.overruns)
    }

    @Test
    fun aDecoderThatKeepsOverrunningIsProbedWithBackoffAndStaysTheReaders() {
        val rule = DecodeDemotions()
        val decoder = Small()
        assertEquals(3, run(rule, decoder, 3) { slow })
        val frames = 20_000
        val probes = run(rule, decoder, frames) { slow }
        assertEquals(probes.toLong(), rule.reprobes)
        assertEquals(0L, rule.restored)
        assertEquals(1L, rule.demotions, "a failed probe is not another demotion")
        // 64 + 128 + ... + 4096 = 8128 frames for the first seven probes, then one every 4096: 7 + (20000 - 8128) / 4096 = 9 probes.
        assertEquals(9, probes)
        assertEquals(DecodePlace.Worker, rule.place(policy, decoder, 16))
    }

    @Test
    fun aRestoredDecoderThatTurnsSlowAgainNeedsThreeStrikesAndStartsTheWaitOver() {
        val rule = DecodeDemotions()
        val decoder = Small()
        run(rule, decoder, 3) { slow }
        run(rule, decoder, DecodeDemotions.FIRST_REPROBE_FRAMES) { slow }
        assertEquals(DecodePlace.Worker, rule.place(policy, decoder, 16))
        // Ask until the (backed-off) probe, which is fast.
        var asks = 1
        while (rule.place(policy, decoder, 16) == DecodePlace.Worker) asks++
        assertEquals(DecodeDemotions.FIRST_REPROBE_FRAMES * 2, asks + 1, "one failure doubled the wait")
        rule.settle(policy, decoder, 16, 100L)
        assertEquals(1L, rule.restored)
        assertEquals(DecodePlace.Loop, rule.place(policy, decoder, 16))
        assertEquals(3, run(rule, decoder, 3) { slow })
        assertEquals(2L, rule.demotions)
        var again = 0
        while (rule.place(policy, decoder, 16) == DecodePlace.Worker) again++
        assertEquals(DecodeDemotions.FIRST_REPROBE_FRAMES, again + 1, "the wait starts over after a restore")
    }
}
