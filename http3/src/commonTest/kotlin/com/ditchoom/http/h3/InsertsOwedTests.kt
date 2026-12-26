package com.ditchoom.http.h3

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Whose the time without room is, as sections come to wait for the peer's insertions and go on. */
class InsertsOwedTests {
    private var withoutRoom = Duration.ZERO
    private val owed = InsertsOwed { withoutRoom }

    @Test
    fun timeWithoutRoomIsOursUnlessASectionWaits() {
        withoutRoom += 3.seconds
        assertEquals(3.seconds, owed.heldBackByUs())
        assertFalse(owed.isOwed())

        owed.one()
        withoutRoom += 5.seconds
        owed.one()
        withoutRoom += 7.seconds
        owed.oneLess()
        withoutRoom += 11.seconds
        assertTrue(owed.isOwed(), "one still waits")
        assertEquals(3.seconds, owed.heldBackByUs())

        owed.oneLess()
        assertFalse(owed.isOwed())
        assertEquals(3.seconds, owed.heldBackByUs(), "what was the peer's stays the peer's")
        withoutRoom += 13.seconds
        assertEquals(16.seconds, owed.heldBackByUs())

        owed.one()
        withoutRoom += 17.seconds
        assertEquals(16.seconds, owed.heldBackByUs())
        owed.oneLess()
        assertEquals(16.seconds, owed.heldBackByUs())
    }
}
