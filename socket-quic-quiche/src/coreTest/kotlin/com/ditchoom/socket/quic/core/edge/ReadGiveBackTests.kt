package com.ditchoom.socket.quic.core.edge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A read buffer goes back only to the sweep, once the stream was idle and nobody has the buffer. */
class ReadGiveBackTests {
    @Test
    fun aBusyStreamKeepsItsBufferBetweenMessages() {
        val model = GiveBackModel()
        model.loopReads(3)
        model.blockReturns(3)
        assertEquals(1, model.memory.out(), "the buffer stays with the stream after the block returned")
        model.loopReads(2)
        model.blockReturns(2)
        assertEquals(1, model.memory.out(), "and serves the next message")
    }

    @Test
    fun theSweepGivesTheBufferBackOnTheSecondVisitWithNoByteBetween() {
        val model = GiveBackModel()
        model.loopReads(3)
        model.blockReturns(3)
        model.sweeps()
        assertEquals(1, model.memory.out(), "bytes arrived since the visit before")
        model.sweeps()
        assertEquals(0, model.memory.out())
        assertEquals("", model.wrong())
    }

    @Test
    fun theSweepLeavesABufferABlockHas() {
        val model = GiveBackModel()
        model.loopReads(3)
        model.sweeps()
        model.sweeps()
        assertEquals(1, model.memory.out(), "the block has it")
        model.blockReturns(3)
        assertEquals("", model.wrong())
    }

    @Test
    fun theControlASweepThatTakesTheBufferABlockHasIsCaught() {
        val model = GiveBackModel(Sweeps.WhoeverHasIt)
        model.loopReads(3)
        model.sweeps()
        model.sweeps()
        assertEquals(0, model.memory.out())
        // The block finds its buffer gone.
        assertFailsWith<IllegalStateException> { model.blockReturns(3) }
    }

    @Test
    fun aBlockThatKeepsSomeKeepsTheBufferAndAStopGivesItBackOnce() {
        val model = GiveBackModel()
        model.loopReads(3)
        model.blockReturns(1)
        model.sweeps()
        model.sweeps()
        assertEquals(1, model.memory.out(), "kept bytes are not swept")
        model.stop()
        model.runs()
        assertEquals(0, model.memory.out())
        model.end()
        model.streamEnds()
        assertEquals("", model.wrong())
    }

    @Test
    fun theLoopThatReadNothingIsSweptAfterTwoVisits() {
        val model = GiveBackModel()
        model.loopReads(0)
        assertEquals(1, model.memory.out(), "taken to read into")
        model.sweeps()
        model.sweeps()
        assertEquals(0, model.memory.out())
    }
}
