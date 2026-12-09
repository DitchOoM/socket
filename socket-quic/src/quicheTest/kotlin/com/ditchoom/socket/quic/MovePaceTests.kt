package com.ditchoom.socket.quic

import com.ditchoom.socket.testkit.flight.recordedTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The migrating transfer's readers against its mover, with the reader given every byte before the mover runs once: the
 * order in which a fast transfer finished with no move made.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MovePaceTests {
    @Test
    fun aReaderGivenEveryByteAtOnceHoldsAtEachThresholdUntilItsMoveIsMade() =
        recordedTest {
            val pace = MovePace(moves = 3, every = 100)
            val reader = launch { pace.reached(1_000) }
            runCurrent()
            for (number in 1..3) {
                assertTrue(reader.isActive, "the reader read on before move $number was made")
                assertEquals(1_000L, pace.due(number).await(), "move $number is due at the bytes the reader held with")
                pace.moved(number)
                runCurrent()
            }
            assertTrue(reader.isCompleted, "the reader reads on once every move is made")
        }

    @Test
    fun theFreePaceLetsAReaderGivenEveryByteAtOnceFinishBeforeAnyMove() =
        recordedTest {
            // The pace of every other test, and the migrating transfer's before: the transfer could end before a move.
            val reader = launch { ReadPace.Free.reached(1_000) }
            runCurrent()
            assertTrue(reader.isCompleted)
        }

    @Test
    fun aReaderBelowTheFirstThresholdReadsOn() =
        recordedTest {
            val pace = MovePace(moves = 3, every = 100)
            val reader = launch { pace.reached(99) }
            runCurrent()
            assertTrue(reader.isCompleted)
            assertFalse(pace.due(1).isCompleted, "no move is due below its threshold")
        }

    @Test
    fun movesThatStopFreeEveryHeldReader() =
        recordedTest {
            val pace = MovePace(moves = 3, every = 100)
            val readers = List(2) { launch { pace.reached(1_000) } }
            runCurrent()
            pace.moved(1)
            runCurrent()
            assertTrue(readers.all { it.isActive }, "the readers read on past move 2 before it was made")
            // A move that hung ends the moves: the readers must not wait for moves never made.
            pace.releaseAll()
            runCurrent()
            assertTrue(readers.all { it.isCompleted })
        }
}
