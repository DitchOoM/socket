package com.ditchoom.socket.quic.core.edge

import kotlin.test.Test
import kotlin.test.assertEquals

/** A receiver's buffer goes back while its lane still has the stream, and the connection's end is told once, whenever it comes. */
class InboxGiveBackTests {
    @Test
    fun bytesThatComeAsTheLaneGivesTheBufferBackDoNotMeetIt() {
        val model = InboxModel()
        model.bytes(3)
        model.memory.onGiveBack = {
            model.memory.onGiveBack = {}
            model.bytes(2)
        }
        model.lane()
        assertEquals(0, model.memory.out(), "the loop took no buffer while the lane had the stream")
        model.bytes(0)
        assertEquals(1, model.memory.out(), "the bytes that came meanwhile")
        assertEquals("", model.wrong())
    }

    @Test
    fun theEndThatComesAsTheLaneGivesTheBufferBackIsToldOnce() {
        val model = InboxModel()
        model.bytes(3)
        model.memory.onGiveBack = {
            model.memory.onGiveBack = {}
            model.end()
        }
        model.lane()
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
    fun theLoopThatWokeForNothingHoldsNothing() {
        val model = InboxModel()
        model.bytes(0)
        assertEquals(0, model.memory.out())
    }
}
