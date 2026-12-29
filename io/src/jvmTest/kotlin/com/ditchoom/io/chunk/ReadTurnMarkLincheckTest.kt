@file:OptIn(InternalIoApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.io.InternalIoApi
import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckSettings
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.concurrent.thread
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
                Staging(BufferFactory.managed()),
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

    /** A reader that leaves while a read has the turn and stops inside what it was lent: whoever is last, the piece went back once. */
    @Test
    fun aPieceAReadStoppedInGoesBackWhateverOrderTheReadAndTheLeavingMeet() =
        Lincheck.runConcurrentTest(1_000, LincheckSettings { modelChecking() }) { leavingRun(stopsInside = true, closes = {}) }

    @Test
    fun aPieceAReadStoppedInGoesBackWhenTheLinkClosesMeanwhile() =
        Lincheck.runConcurrentTest(1_000, LincheckSettings { modelChecking() }) { leavingRun(stopsInside = true, closes = { close() }) }

    @Test
    fun whatTheSourceHasInHandGoesBackWhenTheReadReadAllItWasLentAndTheLinkClosesMeanwhile() =
        Lincheck.runConcurrentTest(1_000, LincheckSettings { modelChecking() }) { leavingRun(stopsInside = false, closes = { close() }) }

    /** Renewed too early (a read still has the turn) nothing changes; renewed after the end the link has its reader again. */
    @Test
    fun whatTheSourceHasInHandGoesBackWhenTheLinkIsRenewedWhileAReadHasTheTurn() =
        Lincheck.runConcurrentTest(1_000, LincheckSettings { modelChecking() }) {
            leavingRun(
                stopsInside = false,
                closes = {
                    close()
                    if (rests()) renew()
                },
                // Where the renewal came first, the read was the next reader's: that one leaves too.
                after = {
                    leave()
                    close()
                },
            )
        }

    // Made before the runs: the loops that build a pool are no part of what is checked.
    private val memory = BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 1, factory = BufferFactory.managed())
    private val bytes = BufferFactory.managed().allocate(1.bytes)

    private fun leavingRun(
        stopsInside: Boolean,
        closes: ReadTurn.() -> Unit,
        after: ReadTurn.() -> Unit = {},
    ) {
        val source = OnePieceInHand()
        val held = HeldChunk(source, Staging(memory))
        val turn = ReadTurn(held)
        val reader =
            thread {
                if (turn.start() == ReadTurn.Start.Took) {
                    // A piece of two runs: one was lent (and is still held if the read stopped inside it), the other is in the source's hand.
                    source.inHand = 1
                    if (stopsInside) {
                        source.lent = 1
                        held.add(bytes)
                    }
                    turn.finish()
                }
            }
        turn.leave()
        turn.closes()
        reader.join()
        turn.after()
        check(source.lent == 0 && source.inHand == 0) { "lent ${source.lent}, in hand ${source.inHand}" }
    }

    /** Touched by whoever has the turn, so plain fields: a second one without it would be a run Lincheck shows. */
    private class OnePieceInHand : ChunkReads {
        var lent = 0
        var inHand = 0

        override fun now(): Any = NotNow

        override suspend fun next(deadline: kotlin.time.Duration): Any = NotNow

        override fun giveBack(bytes: ReadBuffer) {
            lent--
        }

        override fun left() {
            inHand = 0
        }
    }
}
