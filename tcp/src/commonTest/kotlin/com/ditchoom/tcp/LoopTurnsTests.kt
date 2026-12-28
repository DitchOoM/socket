@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.decode.DecodePolicy
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.Runnable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** [LoopTurns] with the test as every thread there is. */
class LoopTurnsTests {
    private val asked = ArrayList<Runnable>()

    private object Still : Clock {
        override fun now(): Nanos = Nanos(0L)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    private class Broken : Error("a bug")

    private val turns =
        LoopTurns(
            Still,
            DecodePolicy.Measured,
            object : TurnRunner {
                override fun ask(turns: Runnable) {
                    asked += turns
                }

                override fun resume(block: Runnable) = block.run()
            },
        )

    /** A turn that breaks takes none of the others with it: they have the next one. */
    @Test
    fun aTurnThatBreaksLeavesTheRestToTheNext() {
        val ran = ArrayList<Int>()
        turns.add { ran += 1 }
        turns.add { throw Broken() }
        turns.add { ran += 3 }
        assertEquals(1, asked.size)
        assertFailsWith<Broken> { asked.removeAt(0).run() }.let { }
        assertEquals(listOf(1), ran)
        asked.removeAt(0).run()
        assertEquals(listOf(1, 3), ran)
        assertEquals(0, asked.size, "turns asked for with nothing left")
    }

    /** What a resumption adds comes after those that wait already, and the turn it is in goes on with it. */
    @Test
    fun whatAResumptionAddsComesAfterThoseThatWait() {
        val ran = ArrayList<Int>()
        turns.add {
            ran += 1
            turns.add { ran += 3 }
        }
        turns.add { ran += 2 }
        asked.removeAt(0).run()
        assertEquals(listOf(1, 2, 3), ran)
        assertEquals(0, asked.size, "turns asked for with nothing left")
    }
}
