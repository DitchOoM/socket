package com.ditchoom.socket.quic.core.edge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A read buffer goes back while its holder still has it: whoever runs at that moment finds the stream not the loop's. */
class ReadGiveBackTests {
    @Test
    fun theLoopCannotHaveAStreamWhoseBufferIsOnItsWayBack() {
        val model = GiveBackModel()
        model.loopReads(3)
        var seen: ReadHold = ReadHold.Idle
        model.memory.onGiveBack = {
            model.memory.onGiveBack = {}
            seen = model.now()
            // The loop runs at this very moment, for bytes that just came.
            model.loopReads(2)
        }
        model.blockReturns(3)
        assertIs<ReadHold.Lent>(seen)
        assertEquals("", model.wrong())
        model.loopReads(2)
        assertEquals(1, model.memory.out(), "the next bytes take a buffer")
        model.blockReturns(2)
        assertEquals("", model.wrong())
    }

    @Test
    fun theControlABlockThatGivesBackAfterItReturnedTakesTheLoopsBuffer() {
        val model = GiveBackModel(GivesBack.AfterItReturned)
        model.loopReads(3)
        var seen: ReadHold = ReadHold.Lent
        model.memory.onGiveBack = { seen = model.now() }
        model.blockReturns(3)
        assertIs<ReadHold.Idle>(seen)
    }

    @Test
    fun aBlockThatKeepsSomeKeepsTheBufferAndAStopGivesItBackOnce() {
        val model = GiveBackModel()
        model.loopReads(3)
        model.blockReturns(1)
        assertEquals(1, model.memory.out())
        model.stop()
        model.runs()
        assertEquals(0, model.memory.out())
        model.end()
        model.streamEnds()
        assertEquals("", model.wrong())
    }

    @Test
    fun theLoopThatReadNothingHoldsNothing() {
        val model = GiveBackModel()
        model.loopReads(0)
        assertEquals(0, model.memory.out())
    }
}
