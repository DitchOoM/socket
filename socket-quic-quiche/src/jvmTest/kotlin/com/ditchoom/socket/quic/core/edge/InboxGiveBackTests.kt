package com.ditchoom.socket.quic.core.edge

import kotlin.test.Test
import kotlin.test.assertEquals

/** A receiver's buffer goes back only to the sweep, never under a delivery, and the connection's end is told once, whenever it comes. */
class InboxGiveBackTests {
    @Test
    fun aBusyStreamKeepsItsBufferBetweenDeliveries() {
        val model = InboxModel()
        model.bytes(3)
        model.lane()
        assertEquals(1, model.memory.out(), "the buffer stays after the receiver took every byte")
        model.bytes(2)
        model.lane()
        assertEquals(1, model.memory.out())
        assertEquals("", model.wrong())
    }

    @Test
    fun theSweepLeavesABufferWhileADeliveryIsOut() {
        val model = InboxModel()
        model.bytes(3)
        model.sweeps()
        model.sweeps()
        assertEquals(1, model.memory.out(), "the lane has the bytes")
        model.lane()
        model.sweeps()
        assertEquals(1, model.memory.out(), "bytes arrived since the visit before")
        model.sweeps()
        assertEquals(0, model.memory.out())
        assertEquals("", model.wrong())
    }

    @Test
    fun bytesThatComeAsTheSweepGivesTheBufferBackFindANewOne() {
        val model = InboxModel()
        model.bytes(3)
        model.lane()
        model.sweeps()
        model.memory.onGiveBack = {
            model.memory.onGiveBack = {}
            model.bytes(2)
        }
        model.sweeps()
        model.lane()
        assertEquals("", model.wrong())
    }

    @Test
    fun theEndThatComesAsTheSweepGivesTheBufferBackIsToldOnce() {
        val model = InboxModel()
        model.bytes(3)
        model.lane()
        model.sweeps()
        model.memory.onGiveBack = {
            model.memory.onGiveBack = {}
            model.end()
        }
        model.sweeps()
        assertEquals("", model.wrong())
    }

    @Test
    fun theEndThatComesDuringACallThatTakesNothingIsTold() {
        val model = InboxModel(takes = 0)
        model.bytes(3)
        model.end()
        model.lane()
        assertEquals("", model.wrong())
    }

    @Test
    fun theEndThatMeetsReadAgainWorkStillQueuedIsToldOnce() {
        val model = InboxModel()
        model.bytes(3)
        model.lane()
        model.end()
        model.late()
        assertEquals("", model.wrong())
    }

    @Test
    fun theLoopThatWokeForNothingIsSweptAfterTwoVisits() {
        val model = InboxModel()
        model.bytes(0)
        assertEquals(1, model.memory.out(), "taken to read into")
        model.sweeps()
        model.sweeps()
        assertEquals(0, model.memory.out())
    }
}
