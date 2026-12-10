@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.transport.loop.InternalSocketLoopApi
import com.ditchoom.transport.loop.LoopClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WriteCoalescingTest {
    @Test
    fun thePropertyNamesTheMode() {
        assertEquals(WriteCoalescing.Turn, WriteCoalescing.named("turn"))
        assertEquals(WriteCoalescing.Immediate, WriteCoalescing.named("immediate"))
        assertEquals(WriteCoalescing.Adaptive, WriteCoalescing.named("adaptive"))
        assertFailsWith<IllegalArgumentException> { WriteCoalescing.named("on") }
    }

    @Test
    fun theForcedModesNeverMoveAndNeverSample() {
        val dear = WriteCoalescing.Turn.gauge(LoopClock.System, SendCostLevel.Cheap)
        val cheap = WriteCoalescing.Immediate.gauge(LoopClock.System, SendCostLevel.Dear)
        repeat(1000) {
            assertEquals(false, dear.due())
            assertEquals(false, cheap.due())
        }
        dear.record(1)
        cheap.record(1_000_000)
        assertEquals(SendCostLevel.Dear, dear.level)
        assertEquals(SendCostLevel.Cheap, cheap.level)
    }

    /** Feeds [nanos] as [n] samples, each one a due gather. */
    private fun SendCost.feed(
        nanos: Long,
        n: Int,
    ) = repeat(n) {
        while (!due()) Unit
        record(nanos)
    }

    @Test
    fun dearSendsTurnItOnAfterTheWarmupAndCheapOnesTurnItOff() {
        val gauge = WriteCoalescing.Adaptive.gauge(LoopClock.System, SendCostLevel.Cheap)
        assertEquals(SendCostLevel.Cheap, gauge.level)
        gauge.feed(10_000, SendCost.WARMUP - 1)
        assertEquals(SendCostLevel.Cheap, gauge.level, "the warmup's samples are dropped")
        gauge.feed(10_000, 16)
        assertEquals(SendCostLevel.Dear, gauge.level, "Windows: ~10 us a send")
        gauge.feed(700, 32)
        assertEquals(SendCostLevel.Cheap, gauge.level, "Linux: ~0.7 us a write")
    }

    @Test
    fun aCostBetweenTheThresholdsHoldsWhateverLevelItIsAt() {
        val gauge = WriteCoalescing.Adaptive.gauge(LoopClock.System, SendCostLevel.Cheap)
        gauge.feed(2_200, 64)
        assertEquals(SendCostLevel.Cheap, gauge.level, "between the thresholds from Cheap stays Cheap")
        gauge.feed(10_000, 32)
        assertEquals(SendCostLevel.Dear, gauge.level)
        gauge.feed(2_200, 64)
        assertEquals(SendCostLevel.Dear, gauge.level, "between the thresholds from Dear stays Dear")
        gauge.feed(1_000, 32)
        assertEquals(SendCostLevel.Cheap, gauge.level)
    }

    @Test
    fun oneGatherInSampleEveryIsTimed() {
        val gauge = WriteCoalescing.Adaptive.gauge(LoopClock.System, SendCostLevel.Cheap)
        val due = (1..SendCost.SAMPLE_EVERY * 4).count { gauge.due() }
        assertEquals(4, due)
    }

    @Test
    fun theStartStateIsTheOsBeliefAndTheSamplesCorrectIt() {
        assertEquals(SendCostLevel.Dear, SendCost.startFor("Windows 11"))
        assertEquals(SendCostLevel.Dear, SendCost.startFor("Mac OS X"))
        assertEquals(SendCostLevel.Cheap, SendCost.startFor("Linux"))
        assertEquals(SendCostLevel.Cheap, SendCost.startFor("FreeBSD"))
        assertEquals(SendCostLevel.Cheap, SendCost.startFor(""))
        val dear = WriteCoalescing.Adaptive.gauge(LoopClock.System, SendCostLevel.Dear)
        assertEquals(SendCostLevel.Dear, dear.level)
        dear.feed(700, SendCost.WARMUP + 32)
        assertEquals(SendCostLevel.Cheap, dear.level, "a Dear start on a cheap link corrects itself")
        val cheap = WriteCoalescing.Adaptive.gauge(LoopClock.System, SendCostLevel.Cheap)
        cheap.feed(10_000, SendCost.WARMUP + 8)
        assertEquals(SendCostLevel.Dear, cheap.level, "a Cheap start on a dear link corrects itself")
    }
}
