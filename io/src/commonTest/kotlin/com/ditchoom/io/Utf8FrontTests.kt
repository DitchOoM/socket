@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import kotlin.test.Test
import kotlin.test.assertEquals

/** The front of a text a frame has room for: never more than its bytes, and never half a character. */
class Utf8FrontTests {
    @Test
    fun aTextThatFitsIsWhole() {
        assertEquals("", "".utf8Front(0))
        assertEquals("done", "done".utf8Front(4))
        assertEquals("\u20AC", "\u20AC".utf8Front(3))
        assertEquals("\uD83D\uDE00", "\uD83D\uDE00".utf8Front(4))
    }

    @Test
    fun aTextThatDoesNotFitEndsBetweenTwoCharacters() {
        assertEquals("don", "done".utf8Front(3))
        assertEquals("a", "a\u00E9".utf8Front(2))
        assertEquals("a", "a\u20AC".utf8Front(3))
        for (room in 1..4) assertEquals("a", "a\uD83D\uDE00".utf8Front(room), "room for $room")
        assertEquals("a\uD83D\uDE00", "a\uD83D\uDE00".utf8Front(5))
    }

    @Test
    fun noFrontIsLongerThanItsRoom() {
        val text = "a\u00E9\u20AC\uD83D\uDE00".repeat(40)
        for (room in 0..text.encodeToByteArray().size) {
            val front = text.utf8Front(room)
            assertEquals(true, front.encodeToByteArray().size <= room, "room for $room")
            assertEquals(true, text.startsWith(front))
        }
    }
}
