@file:OptIn(InternalIoApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.InternalIoApi
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test

/**
 * The read turn's mark, model checked as the actors it has: a look (take the turn, give it back) and a read that starts, is marked
 * when a look has the turn, waits for the look's end, and starts again. The reader and the look are separate actors, so a finish that
 * is delayed past the next look is among the orders checked: whatever the order, every read that was marked is woken (an operation that
 * never resumes is a failure of the model), and none is failed with a read-in-progress it did not cause.
 */
class ReadTurnMarkModel {
    private val turn =
        ReadTurn(
            HeldChunk(
                object : ChunkReads {
                    override fun now(): Any = NotNow

                    override suspend fun next(deadline: kotlin.time.Duration): Any = NotNow
                },
                Staging(BufferFactory.Default),
            ),
        )

    @Operation(nonParallelGroup = "looker")
    fun look() {
        if (turn.startLook()) turn.finish()
    }

    @Operation(nonParallelGroup = "reader")
    suspend fun read() {
        while (true) {
            when (turn.start()) {
                ReadTurn.Start.Took -> {
                    turn.finish()
                    return
                }
                ReadTurn.Start.Closed -> return
                ReadTurn.Start.Marked -> {
                    turn.gate.await()
                    turn.marked()
                }
            }
        }
    }
}

class ReadTurnMarkLincheckTest {
    @Test
    fun everyReadThatWasMarkedForALookIsWokenWhateverOrderTheFinishesAndTheReadsMeet() {
        ModelCheckingOptions()
            .threads(2)
            .actorsPerThread(3)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(40)
            .invocationsPerIteration(3000)
            .check(ReadTurnMarkModel::class.java)
    }
}
