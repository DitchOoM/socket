package com.ditchoom.udp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The two orders in which a send's completion and the loop's "I found no place" can meet, forced one after the other on one thread (the
 * model-checked [SendPlacesLincheckTest] runs them in every interleaving): the loop is told of room once in each, so a link whose
 * sends completed while the loop was marking itself full is never waited on for ever.
 */
class SendPlacesForcedTests {
    private var rooms = 0
    private val places = SendPlaces(most = 2, room = { rooms++ }, cancelled = {})

    private fun fillAndOverflow() {
        assertTrue(places.take())
        assertTrue(places.take())
        assertTrue(!places.take(), "a third send found a place")
    }

    @Test
    fun aCompletionAfterTheLoopMarkedItselfFullWakesTheLoopOnce() {
        fillAndOverflow()
        places.full()
        assertEquals(0, rooms, "the loop was woken with no completion")
        places.giveBack()
        assertEquals(1, rooms)
        places.giveBack()
        assertEquals(1, rooms, "a second completion woke the loop again: the wake is owed once for each time it was told there is none")
        assertTrue(places.take(), "the place a completion gave back was not free")
    }

    @Test
    fun aCompletionBeforeTheLoopMarkedItselfFullIsNotLost() {
        fillAndOverflow()
        // The platform's thread completes a send between the failed take and the mark.
        places.giveBack()
        assertEquals(0, rooms, "nobody was waiting yet")
        places.full()
        assertEquals(1, rooms, "a send completed before the loop marked itself full, and the loop was never told")
        assertTrue(places.take())
    }

    @Test
    fun aLoopThatMarkedItselfFullAgainIsWokenAgain() {
        repeat(3) { round ->
            fillAndOverflow()
            places.full()
            places.giveBack()
            assertEquals(round + 1, rooms, "round $round")
            places.giveBack()
            assertTrue(places.take())
            places.giveBack()
        }
    }
}
