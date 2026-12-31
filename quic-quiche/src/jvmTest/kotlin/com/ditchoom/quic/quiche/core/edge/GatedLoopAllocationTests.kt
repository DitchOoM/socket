package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.quiche.core.conn.CopySlot
import com.ditchoom.quic.quiche.core.conn.CopySlots
import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.loop.Placement
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * What [GatedLoop] counts: a caller that falls further behind in every round is no cost per operation (CI run 52980049173 was red on it),
 * and an allocation per operation and a lost copy slot still are failures. The copies are taken on the loop as an arriving datagram's is,
 * so how deep each round goes is the test's to say and not the host's.
 */
class GatedLoopAllocationTests {
    private val loops = LoopSet(1, clock = RealClock(RealTime.Cost), stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aHoldThatIsDeeperInEveryRoundIsNoCostPerOperation() =
        gated { gate, slots ->
            val rounds =
                gate.measured(LongArray(0), ROUNDS) { round ->
                    val deep = LoopMemory.COPY_SLOTS + DEEPER * (round + 1)
                    gate.onLoop { slots.hold(deep).forEach(slots::give) }
                    OPS
                }
            assertTrue(rounds.loop() < MORE_THAN_THE_HAND_OVER, "${rounds.loop()} B/op" + rounds.evidence())
        }

    @Test
    fun anAllocationPerOperationIsStillCounted() =
        gated { gate, slots ->
            val kept = arrayOfNulls<ByteArray>(OPS.toInt())
            val rounds =
                gate.measured(LongArray(0), ROUNDS) {
                    gate.onLoop {
                        slots.hold(LoopMemory.COPY_SLOTS + 1).forEach(slots::give)
                        for (i in kept.indices) kept[i] = ByteArray(PLANTED)
                    }
                    OPS
                }
            assertTrue(rounds.loop() >= PLANTED, "$PLANTED B were allocated per operation, ${rounds.loop()} counted" + rounds.evidence())
        }

    @Test
    fun aCopySlotThatNeverComesBackFailsTheGate() =
        gated { gate, slots ->
            var lost: List<CopySlot> = emptyList()
            val failure =
                assertFailsWith<AssertionError> {
                    gate.measured(LongArray(0), ROUNDS) { round ->
                        if (round == 0) gate.onLoop { lost = slots.hold(1) }
                        OPS
                    }
                }
            assertTrue("1 copy slots of" in failure.message.orEmpty(), failure.message)
            lost.forEach(slots::give)
        }

    private fun gated(body: suspend (GatedLoop, CopySlots) -> Unit) =
        recordedBlocking {
            skipOnMissingNativeLib(GatedLoopAllocationTests::class) {
                val placed = OnSetupLane.run { loops.place(BufferPool.io, quicheApi) as Placement.Placed }.running
                try {
                    val slots = placed.shared.slots
                    body(GatedLoop.of(loops, placed.loop), slots)
                    assertEquals(slots.cap, slots.available())
                } finally {
                    placed.loop.seatGivenBack()
                }
            }
        }

    /** So many slots lent at once, as so many datagrams that came while one caller was inside. */
    private fun CopySlots.hold(count: Int): List<CopySlot> = List(count) { take() as CopySlot }

    private companion object {
        const val ROUNDS = 7
        const val OPS = 100L

        /** The slots each round holds beyond the round before: 5 in CI's smallest round. */
        const val DEEPER = 40
        const val PLANTED = 208

        /** What the test's own hand-over of a round to the loop allocates there (the list of slots) is under this; [DEEPER] slots are 83 B an operation. */
        const val MORE_THAN_THE_HAND_OVER = 40.0
    }
}
